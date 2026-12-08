import asyncio, ssl, os, re, hmac, secrets, logging
agents={}
FETCHES={"FETCH DEMO", "FETCH IANA", "FETCH EXAMPLE_NET"}
ID=re.compile(r'[a-f0-9]{32}'); KEY=re.compile(r'[a-f0-9]{64}')
async def read(r, timeout=20):
    line=await asyncio.wait_for(r.readline(),timeout)
    if not line: raise EOFError()
    return line.decode('ascii').strip()
async def send(w,s):
    w.write((s+'\n').encode('ascii')); await asyncio.wait_for(w.drain(),10)
async def handle(r,w):
    entry=None; device=None
    try:
        parts=(await read(r)).split()
        if len(parts)!=3: return
        role,device,key=parts
        if not ID.fullmatch(device) or not KEY.fullmatch(key): return
        if role=='AGENT':
            if device in agents: await send(w,'BUSY'); return
            entry=(key,asyncio.Queue(maxsize=4)); agents[device]=entry
            await send(w,'READY')
            while True:
                try: message,future=await asyncio.wait_for(entry[1].get(),10)
                except asyncio.TimeoutError: message,future='PING '+secrets.token_hex(16),None
                try:
                    await send(w,message); reply=await read(r,12)
                    expected=('PONG '+message[5:]) if message.startswith('PING ') else ('ACK '+message[4:])
                    if not (re.fullmatch(r'PAGE [a-f0-9]{2,2048}',reply) and len(reply[5:])%2==0 if message in FETCHES else reply==expected): raise ValueError('Invalid response')
                    if future and not future.done(): future.set_result(reply if message in FETCHES else True)
                except BaseException:
                    if future and not future.done(): future.set_result(False)
                    raise
        elif role=='CLIENT':
            target=agents.get(device)
            if not target or not hmac.compare_digest(key,target[0]): await send(w,'UNAVAILABLE'); return
            await send(w,'READY')
            while True:
                msg=await read(r,60)
                if msg=='PING': await send(w,'PONG'); continue
                if msg not in FETCHES and (not re.fullmatch(r'MSG [a-f0-9]{2,2048}',msg) or len(msg[4:])%2): return
                if agents.get(device) is not target: await send(w,'UNAVAILABLE'); return
                future=asyncio.get_running_loop().create_future()
                try:
                    target[1].put_nowait((msg,future)); ok=await asyncio.wait_for(future,25)
                    await send(w,ok if isinstance(ok,str) else ('DELIVERED' if ok else 'UNAVAILABLE'))
                except (asyncio.QueueFull,asyncio.TimeoutError): await send(w,'UNAVAILABLE')
    except (EOFError, OSError, ValueError, asyncio.TimeoutError) as e: logging.info('Session ended: %s',type(e).__name__)
    finally:
        if entry is not None and agents.get(device) is entry: del agents[device]
        w.close()
        try: await w.wait_closed()
        except Exception: pass
async def main():
    logging.basicConfig(level=logging.INFO)
    ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.minimum_version=ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(os.environ['CERT'],os.environ['KEY'])
    server=await asyncio.start_server(handle,'0.0.0.0',int(os.getenv('PORT','8446')),ssl=ctx,limit=4096,ssl_handshake_timeout=10)
    print('V4.2 relay listening',flush=True)
    async with server: await server.serve_forever()
if __name__=='__main__': asyncio.run(main())
