import subprocess, sys, hashlib, os
from pathlib import Path
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives import hashes, hmac
PROTO=b'Noise_XX_25519_AESGCM_SHA256'
def sha(*p):
 h=hashlib.sha256()
 for x in p: h.update(x)
 return h.digest()
def hm(k,d):
 x=hmac.HMAC(k,hashes.SHA256()); x.update(d); return x.finalize()
def hkdf2(ck,inp):
 t=hm(ck,inp); o1=hm(t,b'\x01'); o2=hm(t,o1+b'\x02'); return o1,o2
class CS:
 def __init__(self): self.k=None; self.n=0
 def set(self,k): self.k=k; self.n=0
 def nb(self):
  n=self.n; self.n+=1
  return b'\0\0\0\0'+((n>>32)&0xffffffff).to_bytes(4,'big')+(n&0xffffffff).to_bytes(4,'big')
 def enc(self,ad,pt): return pt if self.k is None else AESGCM(self.k).encrypt(self.nb(),pt,ad)
 def dec(self,ad,ct): return ct if self.k is None else AESGCM(self.k).decrypt(self.nb(),ct,ad)
def dh(priv,pub): return priv.exchange(X25519PublicKey.from_public_bytes(pub))
ROOT = Path(__file__).resolve().parents[2]
BUILD = Path(os.environ.get("NOISE_TEST_BUILD", str(ROOT / "build" / "noise-handshake-test")))
BCJAR = os.environ.get("BCPROV_JAR", str(ROOT / "upload-channel-handover" / "lib" / "bcprov-jdk18on-1.78.1.jar"))
if not BUILD.exists() or not Path(BCJAR).exists():
    raise SystemExit("先编译 NoiseXX/NoiseTestMain 到 %s，并准备 BouncyCastle jar（BCPROV_JAR）" % BUILD)
cmd=['java','-cp',f'{BUILD}:{BCJAR}','NoiseTestMain']
p=subprocess.Popen(cmd,stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True)
m1=bytes.fromhex(p.stdout.readline().strip()); print('m1 len',len(m1))
ce,cpay=m1[:32],m1[32:]
init=PROTO.ljust(32,b'\0'); h=sha(init,b''); ck=init
h=sha(h,ce); cpay_pt=cpay; h=sha(h,cpay_pt)
se_priv=X25519PrivateKey.generate(); se=se_priv.public_key().public_bytes_raw()
h=sha(h,se); ck,k=hkdf2(ck,dh(se_priv,ce)); cs=CS(); cs.set(k)
ss_priv=X25519PrivateKey.generate(); ss=ss_priv.public_key().public_bytes_raw()
ct=cs.enc(h,ss); h=sha(h,ct)
ck,k=hkdf2(ck,dh(ss_priv,ce)); cs.set(k)
payload=b'attestation-payload'; ct2=cs.enc(h,payload); h=sha(h,ct2)
m2=se+ct+ct2
p.stdin.write(m2.hex()+'\n'); p.stdin.flush()
line=p.stdout.readline().strip(); print('client says',line)
m3=bytes.fromhex(p.stdout.readline().strip()); print('m3 len',len(m3))
enc_s,enc_pay=m3[:48],m3[48:]
cs_static=cs.dec(h,enc_s); h=sha(h,enc_s); print('client static len',len(cs_static))
ck,k=hkdf2(ck,dh(se_priv,cs_static)); cs.set(k)
pt=cs.dec(h,enc_pay); h=sha(h,enc_pay); print('msg3 payload',pt)
k1,k2=hkdf2(ck,b''); print('split ok',k1[:4].hex(),k2[:4].hex())
out=p.stdout.readline().strip(); print('client end',out)
p.wait(timeout=10)
print('responder OK')
