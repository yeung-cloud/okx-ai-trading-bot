#!/usr/bin/env python3
"""Update the existing local Miren pair with Python 3.11+ on Linux.

Use --check to inspect both services and --deploy to update LIVE, then DEMO.
Both routes, dedicated addons and secret references must already exist.
If DEMO fails after LIVE succeeds, the LIVE update remains active.
"""
import argparse
from contextlib import contextmanager, nullcontext
import fcntl
import http.client
import json
import os
import re
from pathlib import Path
import shutil
import ssl
import subprocess
import tempfile
import tomllib

from miren_gateway import ingress_cert

ROOT = Path(__file__).resolve().parents[1]
APPS = {'LIVE': 'okx-quant-live', 'DEMO': 'okx-quant'}
FILES = {'LIVE': 'live.toml', 'DEMO': 'app.toml'}
MYSQL = {'variant': 'small', 'version': '8'}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def values(cfg):
    return {item['key']: item.get('value') for item in cfg['env']}


def validate(configs):
    for mode, app in APPS.items():
        cfg = configs[mode]
        env = values(cfg)
        command = 'paired-entry.sh' if mode == 'DEMO' else 'start-miren.sh'
        require(cfg['name'] == app and cfg['addons'] == {'miren-mysql': MYSQL}
                and cfg['services']['web']['command'] == 'exec /app/' + command,
                f'{mode} app, database or entrypoint mismatch')
        require(len(env) == len(cfg['env']) and env['TRADING_MODE'] == mode
                and env['QUANT_TERMINAL_PAIRED'] == 'true' and env['QUANT_AGENT_AUTO_TRADE_ENABLED'] == 'false',
                f'{mode} unsafe trading configuration')
        refs = {'QUANT_CREDENTIAL_MASTER_KEY': 'credential-master-key',
                'QUANT_TERMINAL_LINKS': 'terminal-links',
                'QUANT_AUTH_PASSWORD': 'bootstrap-admin-password'}
        if mode == 'LIVE':
            refs.update(QUANT_AUTH_USERNAME='bootstrap-admin-name', LIVE_INITIAL_USER_PASSWORD='initial-user-password')
            require(env['QUANT_AUTH_REGISTRATION_ENABLED'] == 'false', 'LIVE registration must stay disabled')
        else:
            require(re.fullmatch('[0-9a-f]{64}', env.get('QUANT_INGRESS_SHA256') or ''),
                    'DEMO requires a local ingress certificate pin')
        for item in cfg['env']:
            key = item['key']
            if key in refs:
                require(item == {'key':key, 'backend':'cluster', 'ref':app+'/'+refs.pop(key)},
                        f'{mode} invalid secret binding for {key}')
            else:
                require('ref' not in item and not key.startswith(('MIREN_', 'MYSQL_', 'SPRING_DATASOURCE_', 'OKX_')),
                        f'{mode} unexpected override for {key}')
        require(not refs, f'{mode} missing secret references')


@contextmanager
def deployment_lock():
    # All checkouts targeting this user's local pair share the same lock.
    path = Path.home() / '.cache' / 'okx-miren-pair.lock'
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with path.open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def stage(root):
    # Start from one source snapshot. The Docker allowlist includes new, uncommitted build inputs.
    live = root / 'LIVE'
    (live / '.miren').mkdir(parents=True)
    shutil.copyfile(ROOT/'.dockerignore', live/'.dockerignore')
    for rule in (live/'.dockerignore').read_text().splitlines():
        if not rule.startswith('!'):
            continue
        pattern = rule[1:]
        require('..' not in Path(pattern).parts, 'Invalid Docker allowlist path')
        for path in ROOT.glob(pattern):
            require(path.is_file() and path.resolve() == path, 'Unexpected build input or symlink')
            target = live / path.relative_to(ROOT)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
    shutil.copytree(live, root / 'DEMO')
    for mode, name in FILES.items():
        shutil.copyfile(ROOT/'.miren'/name, root/mode/'.miren/app.toml')


def cli(*args, cwd=ROOT, capture=True):
    # Do not inherit a target, app or address selected in the calling shell.
    result = subprocess.run(['miren', *args], check=True, cwd=cwd, text=True,
                            env={k:v for k,v in os.environ.items() if not k.startswith('MIREN_')},
                            stdout=subprocess.PIPE if capture else None)
    return result.stdout


def check_bindings(config, env, versions, *, introducing_links=False):
    # Miren reports masked references as "<marker> cluster:path@version".
    for item in config['env']:
        if 'ref' in item:
            key, path = item['key'], item['ref']
            if introducing_links and key == 'QUANT_TERMINAL_LINKS' and key not in env and path in versions:
                continue  # First rollout only. Both post-deployment checks require the actual reference.
            require(path in versions and env[key]['sensitive']
                    and env[key]['value'].endswith(f' cluster:{path}@{versions[path]}'),
                    f'{config["name"]} unexpected secret reference or version for {key}')


def runtime(mode, config, versions, *, introducing_links=False):
    app = APPS[mode]
    flags = ['-C','local','-a',app,'--json']
    addons = json.loads(cli('addon','list',*flags))
    require(len(addons) == 1 and addons[0]['name'] == 'miren-mysql' and addons[0]['status'] == 'active'
            and all(addons[0][k] == v for k,v in MYSQL.items()), f'{app} needs its existing dedicated MySQL 8')
    env = {e['name']:e for e in json.loads(cli('env','list',*flags))}
    check_bindings(config, env, versions, introducing_links=introducing_links)
    require(env['TRADING_MODE']['value'] == mode and env['QUANT_TERMINAL_PAIRED']['value'] == 'true'
            and env['QUANT_AGENT_AUTO_TRADE_ENABLED']['value'] == 'false', f'{app} unexpected running mode')
    require(all(env[k]['source'] == 'addon' for k in ('MYSQL_HOST','MYSQL_DATABASE','MYSQL_USER','MYSQL_PASSWORD')),
            f'{app} unexpected datasource')
    return addons[0]['id'], env['MYSQL_HOST']['value'], env['MYSQL_DATABASE']['value']


def probe(mode, context, peer=False):
    host = APPS['DEMO' if peer else mode] + '.localhost'
    prefix = '/api/peer/quant' if peer else '/api/quant'
    conn = http.client.HTTPSConnection('127.0.0.1', context=context, timeout=10)
    try:
        conn.request('GET', prefix+'/auth/registration-config', headers={'Host':host, 'Origin':'https://'+host})
        response = conn.getresponse()
        require(response.status == 200 and response.getheader('X-Quant-Environment') == mode,
                f'{host}{prefix} did not reach {mode}')
    finally:
        conn.close()


def preflight(configs):
    clusters = json.loads(cli('cluster','list','--json'))
    require(any(c['name']=='local' and not c['via_cloud'] and c['address'] in ('localhost:8443','127.0.0.1:8443')
                for c in clusters), 'Expected a local Miren cluster on loopback')
    routes = json.loads(cli('route','list','-C','local','--json'))
    versions = {s['path']: s['current_version'] for s in json.loads(cli('secret','list','-C','local','--json'))
                if s['backend'] == 'cluster'}
    for mode, app in APPS.items():
        require(any(r['host']==app+'.localhost' and r['app']=='app/'+app and r['service']=='web'
                    and not r['maintenance'] for r in routes), f'{app} route is not ready')
    db = {m: runtime(m, configs[m], versions, introducing_links=True) for m in APPS}
    require(all(a and b and a != b for a,b in zip(db['LIVE'],db['DEMO'])), 'MySQL isolation check failed')
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.load_verify_locations(cadata=ingress_cert('127.0.0.1', values(configs['DEMO'])['QUANT_INGRESS_SHA256']))
    for mode in APPS:
        probe(mode, ctx)
    return db, ctx, configs, versions


def deploy(mode, folder):
    print('Updating local', mode, flush=True)
    cli('deploy','-C','local','-a',APPS[mode],'-d',str(folder),'-y','-q',cwd=folder,capture=False)


def verify(mode, state):
    db, ctx, configs, versions = state
    require(runtime(mode, configs[mode], versions) == db[mode], f'{mode} database identity changed')
    probe(mode, ctx)
    if mode == 'DEMO':
        probe('LIVE', ctx, peer=True)


def run(apply):
    lock = deployment_lock() if apply else nullcontext()
    with lock, tempfile.TemporaryDirectory(prefix='okx-miren-') as tmp:
        root = Path(tmp)
        stage(root)
        configs = {mode:tomllib.loads((root/mode/'.miren/app.toml').read_text()) for mode in APPS}
        validate(configs)
        state = preflight(configs)
        for mode in APPS:  # LIVE first. Any failure stops the rollout.
            if apply:
                deploy(mode, root/mode)
            verify(mode, state)
            print(mode, 'verified')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    action = parser.add_mutually_exclusive_group()
    action.add_argument('--check', action='store_true', help='read-only checks (default)')
    action.add_argument('--deploy', action='store_true', help='update local LIVE and DEMO in order')
    try:
        run(parser.parse_args().deploy)
    except (KeyError, ValueError, OSError, subprocess.CalledProcessError, http.client.HTTPException) as error:
        raise SystemExit(f'Local Miren pair stopped: {error}') from None
