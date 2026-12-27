set -uo pipefail
cat > /tmp/u.py <<'P'
import importlib.machinery, importlib.util, os, pathlib, sys
l = importlib.machinery.SourceFileLoader("fa", "scripts/agent/film-android"); fa = importlib.util.module_from_spec(importlib.util.spec_from_loader("fa", l)); l.exec_module(fa)
fa.OUT.mkdir(parents=True, exist_ok=True); fa.install_sdk(pathlib.Path(os.environ["ANDROID_HOME"]), "35")
fa.run([fa.ROOT / "scripts/mobile/build-android-core.sh", "--abi", "x86_64"], fa.OUT / "core.log", limit=1800, cwd=fa.ROOT)
P
python3 -B /tmp/u.py; echo "UNIT core exit $?"
F=$PWD/apps/android/app/src/main/kotlin/com/ardia/android/sync/DocumentSyncFolder.kt
t() { (cd apps/android && timeout 1200 ./gradlew --console=plain -Pardia.core.abis=x86_64 -Pardia.core.prebuilt=true -PardiaBuildRoot=$RUNNER_TEMP/u -x buildArdiaCore :app:testDebugUnitTest --tests '*DocumentSyncFolderTest*') > /tmp/$1.log 2>&1; echo "UNIT $1 exit $?"; grep -E "^e: |FAILED|AssertionError|Exception|tests completed|at com.ardia" /tmp/$1.log | cut -c1-260 | sed 's/^/UNIT    /' | head -40; python3 - <<'P'
import glob,os,re
for f in glob.glob(os.environ["RUNNER_TEMP"]+"/u/**/TEST-*DocumentSyncFolderTest.xml",recursive=True):
    s=open(f).read(); print("UNIT   ",re.search(r"<testsuite [^>]*",s)[0][:200]); [print("UNIT   ",m[:260]) for m in re.findall(r'<failure message="([^"]*)',s)]
P
}
t fixed; cp $F /tmp/keep
plant() { python3 - "$F" "$2" "$3" <<'P'
import sys
f,o,n=sys.argv[1:]; s=open(f).read(); assert s.count(o)==1,(o,s.count(o)); open(f,"w").write(s.replace(o,n))
P
t "$1"; cp /tmp/keep $F; }
plant fault-renames-at-once 'if (!storesAtOnce) {' 'if (false) {'
plant fault-reads-an-unnoticed-file 'if (item == null || item.size == 0L) throw NotProven()' ''
plant fault-keeps-a-broken-file '            keeps = false
            throw broken' '            throw broken'
plant fault-removes-during-the-upload '            keeps = true
' ''
plant fault-replaces 'if (existing != null) throw AlreadyThere()' ''
plant fault-stopped-create-is-kept 'if (made != null && !directory) discard(made)' ''
plant fault-late-create-is-kept 'if (!directory) DocumentsContract.deleteDocument(resolver, made)' ''
