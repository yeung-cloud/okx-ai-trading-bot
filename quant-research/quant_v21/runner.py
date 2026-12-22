"""Rebuild offline test harnesses from an immutable baseline or this working tree.

No server, Spring application, API key, arbitrary Java class or connection string is accepted.
Only tagged measurements and tables are retained. Temporary Maven/Mockito output stays local.
"""
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET
import zipfile

from .metrics import digest, require

ROOT = Path(__file__).resolve().parents[2]
LAB = ROOT / ".data/quant-lab"
BASE = LAB / "20261222-v1-baseline"
FROZEN = "115e1f1a5b8efe29746b983b8c3f68e21002f4feb9159019b618fa4be6eb4124"
ARCHIVE = "046c2077ca25cefcb7b52d5a4eb3d27ea4336ced151ea99c516a0a18778feb4c"
TEST = "src/test/java/com/example/quant/"
CLASSES = "com.example.quant."
TEST_DATA = {
    "ake-20261119-5m.csv": "583ade6cbc9b4fd727b76d332d7d595367ea2c90354022d085a10c38ebe8098c",
    "fund-btc-1h-20261214.csv": "c1e1f7443c9bf1ca447cb6d51a71e7ea333c5ac844fa4ad450919ae969f636af",
    "application-test.yml": "1a4e52941aca767cdaf30b6f08eda6e963be45718a0b882fde0f0eb7a9ed73aa",
    "mockito-extensions/org.mockito.plugins.MockMaker":
        "8eca853a5a457f17e0479b71dfbe95f2a13aff9eeff250261ecdc8ca9b847a6a",
}
HISTORY = {
    "BTC": "cadb96e2eb3d88e4df02352784b7a17963643ae37da12748ed577bd6559a6d43",
    "ETH": "ad0d10a0d450363cd53511e5635fbdc0dd1e12a80f846b07bde8d509f6074fa5",
}
HARNESS = ["agent/platform/" + item for item in (
    "SingleSymbolBenchmarkFixture", "SingleSymbolP0Benchmark", "ExecutionWindowProfile",
    "ExecutionQuotaProfile", "ExecutionRoundTripProfile", "ExecutionRegimeReplay", "ExecutionRegimeReplayData"
)] + ["crypto/OkxPermitProfile", "agent/market/BookPrefilterProfile", "agent/market/BookPrefilterParityTest"]
PROFILES = ("load", "history", "transport", "windows", "permits", "quota", "books")
EXTRA = ("unknown", "stall", "soak")
TABLES = ("counts", "events", "samples", "semantics", "reference", "protection", "timing", "stages")


def fresh(root, name):
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}",name) and root.resolve() == root.absolute(),
            "expected a new simple name inside the offline lab")
    path = root / name
    path.mkdir(mode=0o700)
    return path


def regular(path, expected=None):
    require(path.is_file() and path.resolve() == path.absolute(), "invalid source " + path.name)
    data = path.read_bytes()
    require(not expected or sha256(data).hexdigest() == expected, "changed file " + path.name)
    return data


def pinned_sources(archive, expected):
    files = {}
    with zipfile.ZipFile(archive) as z:
        for info in z.infolist():
            k = info.filename
            require(k in expected and k not in files and info.file_size < 10_000_000 and
                    (k == "pom.xml" or re.fullmatch(r"src/(main|test)/[a-zA-Z0-9_/.-]+\.(java|sql)", k)) and
                    ".." not in k and "//" not in k, "unexpected archive member")
            contents = z.read(info)
            require(sha256(contents).hexdigest() == expected[k], "invalid baseline file " + k)
            files[k] = contents
    require(files.keys() == expected.keys(), "incomplete V1 source archive")
    return files


def environment():
    url = "jdbc:h2:mem:quant_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    return dict(HOME=str(Path.home()), PATH="/usr/bin:/bin", LANG="C.UTF-8", TZ="Asia/Tokyo",
                SPRING_DATASOURCE_URL=url, MYSQL_URL=url, SPRING_DATASOURCE_DRIVER_CLASS_NAME="org.h2.Driver",
                JAVA_TOOL_OPTIONS="-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=1 -Dhttps.proxyHost=127.0.0.1 "
                                  "-Dhttps.proxyPort=1 -Dhttp.nonProxyHosts=localhost|127.*|[::1]")


def sources(version):
    if version == "V1":
        manifest = json.loads(regular(BASE/"baseline.json", FROZEN))
        expected = {k:v for k,v in manifest["sources"].items() if k == "pom.xml" or k.startswith("src/")}
        require(len(expected) == 936, "unrecognized manifest")
        regular(BASE/"java-baseline.zip", ARCHIVE)
        data = pinned_sources(BASE/"java-baseline.zip", expected)
    else:
        require(version == "V2", "unknown engine")
        data = {"pom.xml":regular(ROOT/"pom.xml")}
        for directory, glob in (("src/main/java","*.java"),("src/test/java","*.java"),
                                ("src/main/resources/db/migration","*.sql")):
            for path in (ROOT/directory).rglob(glob):
                data[str(path.relative_to(ROOT))] = regular(path)
    for name, sha in TEST_DATA.items():
        key = "src/test/resources/" + name
        data[key] = regular(ROOT/key, sha)
    return data


def harness():
    return {TEST+c+".java":regular(ROOT/(TEST+c+".java")) for c in HARNESS}


def hashes(files):
    return {k:sha256(v).hexdigest() for k,v in sorted(files.items())}


def execute(root, label, args, timeout=240):
    path = root/(label+".log")
    # All commands and entry points come from the fixed list below. Never run scripts in the working tree.
    with path.open("xb") as out:
        result = subprocess.run(args,check=False,env=environment(),cwd=root,timeout=timeout,
                                stdin=subprocess.DEVNULL,stdout=out,stderr=subprocess.STDOUT)
    if result.returncode:
        lines = path.read_text(errors="replace").splitlines()
        diagnostic = [s[:200] for s in lines if s.startswith(("[ERROR]","Exception in thread",
                                                               "Caused by:", "SOAK_CHECK", "	at com.example."))]
        if label == "javac":
            diagnostic = [s[:200] for s in lines if "error:" in s]
        raise RuntimeError(f"{label} exited {result.returncode}\n" + "\n".join(diagnostic[:6]))
    return path


def build(root, code, helpers):
    for k, data in code.items():
        target = root/k
        target.parent.mkdir(exist_ok=True,parents=True)
        target.write_bytes(data)
    execute(root,"compile",["mvn","-B","-ntp","-o","-Dtest=OkxMarketServiceTest","test"])
    report = next((root/"target/surefire-reports").glob("TEST-*OkxMarketServiceTest.xml"))
    suite = ET.parse(report)
    require(int(suite.getroot().attrib["tests"]) > 0 and
            all(int(suite.getroot().attrib[k]) == 0 for k in ("errors","failures","skipped")), "build probe failed")
    entries = suite.find(".//property[@name='java.class.path']").attrib["value"].split(os.pathsep)
    jars = [p for p in entries if p.endswith(".jar") and Path(p).is_file()]
    require(len(jars) > 60,"incomplete test classpath")
    cp = os.pathsep.join(["target/test-classes","target/classes",*jars])
    files = []
    for k, data in helpers.items():
        target = root/"helpers"/k
        target.parent.mkdir(exist_ok=True,parents=True)
        target.write_bytes(data)
        files.append(str(target))
    execute(root,"javac",["javac","-proc:none","--release","17","-d","harness","-cp",cp,*files])
    return "harness"+os.pathsep+cp


def jobs(v):
    base = "agent.platform."
    return {
        "history": (base+"ExecutionRegimeReplay",[v,"history"],("REPLAY ", "REPLAY_COMPLETE ")),
        "load": (base+"SingleSymbolP0Benchmark",[v,"full","load"],()),
        "windows": (base+"ExecutionWindowProfile",[v],("WALL ",)),
        "transport": (base+"ExecutionRoundTripProfile",[v],("TRANSPORT ",)),
        "quota": (base+"ExecutionQuotaProfile",[v,"VERIFIED"],("QUOTA ",)),
        "unknown": (base+"ExecutionQuotaProfile",[v],("QUOTA ",)),
        "permits": ("crypto.OkxPermitProfile",[],("PERMIT ",)),
        "books": ("agent.market.BookPrefilterProfile",[v],("PREFILTER_SAMPLE ","PREFILTER_SYNTHETIC ")),
        "stall": ("research.ResearchWorkerTest",["stall"],("FAULT_SHADOW ",)),
        "soak": (base+"ExecutionSoak",["1805"],("SOAK ",))
    }


def run(version, name, profiles):
    require(profiles and len(set(profiles)) == len(profiles) and
            set(profiles) <= set(PROFILES + (EXTRA if version == "V2" else ())), "invalid profiles")
    code, helpers = sources(version), harness()
    location = fresh(LAB,name)
    info = dict(schema="okx-execution/1", engine=version, profiles=list(profiles), simulated=True,
                source_sha256=digest(hashes(code)), harness_sha256=digest(hashes(helpers)),
                exchange_processing_ms=None, live_fills=None)
    with TemporaryDirectory(prefix="quant-execution-") as tmp:
        root = Path(tmp)
        cp = build(root,code,helpers)
        commands = {}
        if "history" in profiles:
            (root/"history").mkdir()
            for coin, fingerprint in HISTORY.items():
                file = coin+"-USDT-SWAP-candlesticks-2026-01.zip"
                (root/"history"/file).write_bytes(regular(ROOT/".data/fund-scout"/file, fingerprint))
        for profile in profiles:
            print(f"SIMULATED {version} {profile}",flush=True)
            entry, args, prefixes = jobs(version)[profile]
            command = [CLASSES+entry,*args]
            commands[profile] = command
            result = execute(root,profile,["java","-Djava.io.tmpdir="+tmp,"-Xms256m","-Xmx1g",
                                          "-Djdk.attach.allowAttachSelf=true","-cp",cp,*command],
                             2400 if profile == "soak" else 600)
            if profile == "load":
                for stem in TABLES:
                    filename = stem+".tsv"
                    (location/filename).write_bytes(regular(root/"load"/filename))
            else:
                with result.open(encoding="utf8") as stream:
                    selected = [line for line in stream if line.startswith(prefixes)]
                require(selected, profile + " returned no samples")
                (location/(profile+".txt")).write_text("".join(selected),encoding="utf8")
    info["commands"] = commands
    info["files"] = hashes({path.name:regular(path) for path in location.iterdir()})
    info["file_set_sha256"] = digest(info["files"])
    (location/"manifest.json").write_text(json.dumps(info,indent=2,sort_keys=True)+"\n")
    print("OFFLINE_COMPLETE",location,info["file_set_sha256"],flush=True)
    return info
