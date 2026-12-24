"""Run with a pinned model and the JVM classpath. Never log prompt text or generated messages."""
import base64,hashlib,subprocess,sys,time
from pathlib import Path
import litert_lm as lm
model,classpath,*langs=sys.argv[1:]
with open(model,"rb") as f:
    if hashlib.file_digest(f,"sha256").hexdigest()!="5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d":
        raise ValueError("Unexpected model")
print("Verified E4B model SHA-256",flush=True)
with lm.Engine(model,backend=lm.Backend.CPU(thread_count=4),max_num_tokens=2048,cache_dir=str(Path(model).resolve().parent)) as engine:
    with subprocess.Popen(["java","-cp",classpath,"dev.lantahur.lab.ProbeKt",*(langs or ["0","3","4"])],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True) as jvm:
        for line in jvm.stdout:
            if not line.startswith("RUN "):
                print(line.strip(),flush=True)
                continue
            _,lang,i,seed,data=line.split()
            prompt=base64.b64decode(data).decode()
            start=time.monotonic()
            config=lm.SamplerConfig(top_k=20,top_p=0.9,temperature=0.5,seed=int(seed))
            with engine.create_conversation(sampler_config=config,max_output_tokens=64) as conv:
                msg=conv.send_message(prompt)
                reply=''.join(x.get('text','') for x in msg['content'] if x.get('type','text')=='text')
            print(f"Inference language={lang} message={i} seconds={time.monotonic()-start:.2f}",flush=True)
            print(base64.b64encode(reply.encode()).decode(),file=jvm.stdin,flush=True)
        if jvm.wait()!=0: raise RuntimeError("Kotlin check failed")
