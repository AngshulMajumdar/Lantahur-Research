"""Live TLS test for the actual Kotlin client and outbox with desktop substitutes for Android APIs."""
import os,sys,subprocess
from pathlib import Path
sys.path.insert(0,"relay")
from lab import Lab

def run(*args,**kw):
    return subprocess.run(args,check=True,**kw)

dest=Path("build/advisory")
dest.mkdir(exist_ok=True,parents=True)
src=Path("app/src/main/java/dev/lantahur/lab")
tests=Path("checks/advisory")
lib=Path(os.environ["GRADLE_HOME"])/"lib"
signal=next((Path(os.environ["GRADLE_USER_HOME"])/"caches/modules-2/files-2.1/org.signal/libsignal-client/0.86.5").glob("*/*.jar"))
import hashlib
jar=Path(os.environ["JSON_JAR"])
assert hashlib.sha256(jar.read_bytes()).hexdigest()=="3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796"
cp=f"{dest}:{signal}:{jar}:{lib}/*"
thread=(src/"ThreadStore.kt").read_text()
thread=thread[:thread.index("    private fun bioKey(")]+thread[thread.index("    private fun session("):].replace("private fun session(","fun session(")
(dest/"ThreadStore.kt").write_text("\n".join(l for l in thread.splitlines() if not l.startswith("import android.security")))

run("javac","-proc:none","-cp",cp,"-d",dest,"app/src/main/java/dev/lantahur/lab/PeerSession.java")
# Exercise real plan construction, presentation and commits with synthetic
# candidate strings. Native inference itself is not used by this host test.
cover=(src/"CoverDialogue.kt").read_text()
cover=cover[:cover.index("    private fun <T> runEngine")]+cover[cover.index("    fun commit("):cover.index("    /** Synthetic one-phone")]+"}"
(dest/"CoverDialogue.kt").write_text("\n".join(l for l in cover.splitlines() if not l.startswith("import com.google.ai.edge")))
ui=(src/"ChatActivity.kt").read_text()
interfaces=ui[ui.index("    interface Channel"):ui.index("    private val composer")]
interfaces+=ui[ui.index("    interface Client"):ui.index("    private val pilot")]
(dest/"Host.kt").write_text((tests/"Host.kt").read_text().replace("// INTERFACES",interfaces))
code=(src/"Pilot.kt").read_text().splitlines()
(dest/"Pilot.kt").write_text("\n".join('        require(fields[0].startsWith("https://127.0.0.1:"))' if "ORIGIN_RULE" in l else l for l in code))
box=(src/"PublicOutbox.kt").read_text()
box=box[:box.index("    private fun key(")]+"""    private fun key(create:Boolean)=Context.testKey(file.baseFile,create)
"""+box[box.index("    private fun save("):]
(dest/"PublicOutbox.kt").write_text("\n".join(l for l in box.splitlines() if not l.startswith("import android.security")))
run("java","-cp",f"{lib}/*","org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
    "-jvm-target","17","-cp",f"{dest}:{signal}:{jar}:{lib}/kotlin-stdlib-2.3.0.jar","-d",dest,
    *(src/(f+".kt") for f in ("ReplyFrame","SendMode","Temporal")),
    *(p for p in tests.glob("*.kt") if p.name!="Host.kt"),*dest.glob("*.kt"))
with Lab() as lab:
    pair=lab.issue()
    (lab.root/"origin").write_text(f"https://127.0.0.1:{lab.port}")
    for side in ("A","B"):
        (lab.root/side).write_text(pair[side])
    trust=lab.root/"trust"
    run("keytool","-importcert","-noprompt","-file",lab.cert,"-keystore",trust,"-storepass","changeit")
    run("java","-Xmx512m",f"-Djavax.net.ssl.trustStore={trust}","-Djavax.net.ssl.trustStorePassword=changeit",
        "-cp",cp,"dev.lantahur.lab.HostKt",lab.root,timeout=150)
    print("PASS persistent relay integrity",lab.operator("verify"))
