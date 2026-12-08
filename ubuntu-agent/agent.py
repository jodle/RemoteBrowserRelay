import os, pathlib, secrets, socket, ssl, time
p=pathlib.Path.home()/'.networkrelay-v3'; p.mkdir(mode=0o700,exist_ok=True)
f=p/'identity'
if not f.exists():
    fd=os.open(f,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with os.fdopen(fd,'w') as out: out.write(secrets.token_hex(16)+' '+secrets.token_hex(32))
device,key=f.read_text().split()
print('Device ID:',device,'\nPairing key:',key,flush=True)
host=os.getenv('RELAY_HOST','myrelay20262026.duckdns.org'); port=int(os.getenv('PORT','8445'))
while True:
    try:
        with socket.create_connection((host,port),10) as raw, ssl.create_default_context().wrap_socket(raw,server_hostname=host) as s:
            s.settimeout(None)
            with s.makefile('rb') as r:
                s.sendall(f'AGENT {device} {key}\n'.encode())
                if r.readline(4096)!=b'READY\n': raise OSError('Registration rejected')
                print('Registered',flush=True)
                while True:
                    line=r.readline(4096)
                    if line.startswith(b'MSG '):
                        print('Message:',bytes.fromhex(line[4:].decode().strip()).decode('utf-8',errors='replace'),flush=True); s.sendall(b'ACK '+line[4:]); continue
                    if not line.startswith(b'PING ') or len(line)!=38: raise OSError('Connection closed or invalid message')
                    s.sendall(b'PONG '+line[5:])
    except (OSError,ValueError) as e: print('Retry:',e,flush=True); time.sleep(3)
