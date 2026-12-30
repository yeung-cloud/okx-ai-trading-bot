"""Offline regressions for the existing local Miren pair. Never invoke Miren."""
import copy
import json
from pathlib import Path
import tempfile
import tomllib
import unittest
from unittest.mock import patch

import miren_pair as pair
import miren_gateway as gateway


class PairTest(unittest.TestCase):
    def setUp(self):
        self.configs = {mode: tomllib.loads((pair.ROOT/'.miren'/file).read_text())
                        for mode,file in pair.FILES.items()}
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        home = patch.object(Path, 'home', return_value=Path(temp.name))
        home.start()
        self.addCleanup(home.stop)

    def test_repeated_builds_keep_independent_apps_and_only_ship_inputs(self):
        for _ in range(2):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                pair.stage(root)
                for mode, name in [('LIVE', 'okx-quant-live'), ('DEMO', 'okx-quant')]:
                    folder = root / mode
                    cfg = tomllib.loads((folder / '.miren/app.toml').read_text())
                    self.assertEqual(cfg, self.configs[mode])
                    self.assertEqual(cfg['name'], name)
                    self.assertEqual(cfg['addons']['miren-mysql'], {'variant':'small','version':'8'})
                    self.assertEqual(pair.values(cfg)['TRADING_MODE'], mode)
                    for item in cfg['env']:
                        if 'ref' in item:
                            self.assertTrue(item['ref'].startswith(name + '/'))
                            self.assertNotIn('value', item)
                    for src in ['Dockerfile','scripts/start-miren.sh','scripts/paired-entry.sh',
                                'scripts/paired.conf','scripts/miren_gateway.py','frontend/src/api/terminal.ts']:
                        self.assertTrue((folder / src).is_file(), src)
                    for excluded in ['.env','.git','.aws','.data','target','frontend/node_modules',
                                     'scripts/ingress.crt','.miren/live.toml']:
                        self.assertFalse((folder / excluded).exists(), excluded)

    def test_unsafe_manifest_is_rejected(self):
        demo = self.configs['DEMO']
        self.assertRegex(pair.values(demo).get('QUANT_INGRESS_SHA256',''), r'^[0-9a-f]{64}$')
        for file in ('paired-entry.sh', 'miren_gateway.py'):
            self.assertIn('QUANT_INGRESS_SHA256', (pair.ROOT/'scripts'/file).read_text())
        changed = copy.deepcopy(self.configs)
        next(e for e in changed['DEMO']['env'] if e['key']=='QUANT_INGRESS_SHA256')['key']='MIREN_INGRESS_SHA256'
        with self.assertRaises(ValueError):
            pair.validate(changed)
        for key, value in [('TRADING_MODE','DEMO'),('QUANT_TERMINAL_PAIRED','false'),
                           ('QUANT_AGENT_AUTO_TRADE_ENABLED','true')]:
            changed = copy.deepcopy(self.configs)
            next(e for e in changed['LIVE']['env'] if e['key']==key)['value'] = value
            with self.assertRaises(ValueError):
                pair.validate(changed)
        for mode in self.configs:
            changed = copy.deepcopy(self.configs)
            changed[mode]['addons']['miren-mysql']['variant']='shared'
            with self.assertRaises(ValueError):
                pair.validate(changed)
            changed = copy.deepcopy(self.configs)
            next(e for e in changed[mode]['env'] if 'ref' in e)['ref']='other/credential-master-key'
            with self.assertRaises(ValueError):
                pair.validate(changed)

    def test_check_never_deploys_and_live_failure_stops_demo(self):
        with patch.object(pair,'preflight'), patch.object(pair,'verify'), patch.object(pair,'deploy') as deploy:
            pair.run(False)
            deploy.assert_not_called()
            deploy.side_effect = RuntimeError('offline failure')
            with self.assertRaises(RuntimeError):
                pair.run(True)
            self.assertEqual([c.args[0] for c in deploy.call_args_list], ['LIVE'])

    def test_existing_binding_must_match_path_and_version(self):
        cfg = self.configs['LIVE']
        refs = {item['ref']: '123' for item in cfg['env'] if 'ref' in item}
        env = {item['key']: {'value':'ref cluster:'+item['ref']+'@123', 'sensitive':True}
               for item in cfg['env'] if 'ref' in item}
        pair.check_bindings(cfg, env, refs)
        link = env.pop('QUANT_TERMINAL_LINKS')
        pair.check_bindings(cfg, env, refs, introducing_links=True)
        with self.assertRaises(KeyError):
            pair.check_bindings(cfg, env, refs)
        with self.assertRaises(ValueError):
            pair.check_bindings(cfg, env, {}, introducing_links=True)
        env['QUANT_TERMINAL_LINKS'] = link
        key = env['QUANT_CREDENTIAL_MASTER_KEY']
        original = key['value']
        for bad in [original.replace('-live/', '/'), original.replace('@123', '@456'), 'literal']:
            key['value'] = bad
            with self.assertRaises(ValueError):
                pair.check_bindings(cfg, env, refs)

    def test_second_deployment_cannot_overlap_first(self):
        with pair.deployment_lock(), self.assertRaises(BlockingIOError):
            with pair.deployment_lock():
                self.fail('concurrent deployment was allowed')

    def test_shared_database_or_nonlocal_target_stops_before_update(self):
        clusters = [{'name': 'local', 'via_cloud': False, 'address': 'localhost:8443'}]
        routes = [{'host': app+'.localhost', 'app': 'app/'+app, 'service': 'web', 'maintenance': False}
                  for app in pair.APPS.values()]
        replies = [json.dumps(clusters), json.dumps(routes), '[]']
        with patch.object(pair, 'cli', side_effect=replies), \
             patch.object(pair, 'runtime', return_value=('same', 'same', 'same')), \
             patch.object(pair, 'deploy') as deploy:
            with self.assertRaisesRegex(ValueError, 'isolation'):
                pair.run(True)
            deploy.assert_not_called()
        clusters[0]['via_cloud'] = True
        with patch.object(pair, 'cli', return_value=json.dumps(clusters)), patch.object(pair, 'deploy') as deploy:
            with self.assertRaisesRegex(ValueError, 'loopback'):
                pair.run(True)
            deploy.assert_not_called()

    def test_peer_probe_requires_live_response_at_original_origin(self):
        with patch.object(pair.http.client, 'HTTPSConnection') as connection:
            conn = connection.return_value
            response = conn.getresponse.return_value
            response.status = 200
            response.getheader.return_value = 'DEMO'
            with self.assertRaisesRegex(ValueError, 'did not reach LIVE'):
                pair.probe('LIVE', None, peer=True)
            conn.request.assert_called_once_with('GET', '/api/peer/quant/auth/registration-config',
                headers={'Host':'okx-quant.localhost', 'Origin':'https://okx-quant.localhost'})
            conn.close.assert_called_once()

    def test_failed_live_verification_stops_before_demo(self):
        with patch.object(pair,'preflight'), patch.object(pair,'verify',side_effect=ValueError), \
             patch.object(pair,'deploy') as deploy:
            with self.assertRaises(ValueError):
                pair.run(True)
            self.assertEqual([c.args[0] for c in deploy.call_args_list], ['LIVE'])

    def test_both_pools_are_checked_after_update(self):
        actions=[]
        with patch.object(pair,'preflight'), patch.object(pair,'verify',side_effect=lambda mode,*_:actions.append('check '+mode)), \
             patch.object(pair,'deploy',side_effect=lambda mode,*_:actions.append(mode)):
            pair.run(True)
        self.assertEqual(actions, ['LIVE','check LIVE','DEMO','check DEMO'])

    def test_gateway_only_accepts_pinned_cert_and_private_route(self):
        route='eth0 00000000 0136080A 0003 0 0 0 00000000'
        self.assertEqual(gateway.default_gateway(route), '10.8.54.1')
        for bad in ['',route.replace('0136080A','08080808'),route.replace('0003','0000')]:
            with self.assertRaises(ValueError):
                gateway.default_gateway(bad)
        with self.assertRaises(ValueError):
            gateway.checked_pem(b'untrusted', '0'*64)


if __name__=='__main__':
    unittest.main()
