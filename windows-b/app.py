"""Desktop controls for NetworkRelay Windows B (Python/Tkinter)."""
import asyncio
import json
import os
from pathlib import Path
import queue
import secrets
import threading
import tkinter as tk
from tkinter import messagebox, ttk
from agent import Agent

CONFIG = Path(os.environ.get('LOCALAPPDATA', str(Path.home()))) / 'NetworkRelayB' / 'settings.json'


class App:
    def __init__(self, root):
        self.root = root
        root.title('NetworkRelay — Windows B')
        root.geometry('710x490')
        self.events = queue.Queue()
        self.loop = self.task = self.thread = None
        try:
            settings = json.loads(CONFIG.read_text(encoding='utf-8'))
        except (OSError, ValueError):
            settings = {}
        self.host = tk.StringVar(value=settings.get('host', 'myrelay20262026.duckdns.org'))
        self.device = tk.StringVar(value=settings.get('device', secrets.token_hex(16)))
        self.key = tk.StringVar(value=settings.get('key', secrets.token_hex(32)))
        self.status = tk.StringVar(value='Stopped')
        frame = ttk.Frame(root, padding=18)
        frame.pack(fill='both', expand=True)
        ttk.Label(frame, text='Windows B · Internet exit device', font=('Segoe UI', 16)).pack(anchor='w')
        self.entries = []
        for label, variable, hidden in [('Relay hostname', self.host, False), ('Device ID', self.device, False), ('Pairing key', self.key, True)]:
            ttk.Label(frame, text=label).pack(anchor='w', pady=(10, 0))
            entry = ttk.Entry(frame, textvariable=variable, show='*' if hidden else '')
            entry.pack(fill='x')
            self.entries.append(entry)
        buttons = ttk.Frame(frame)
        buttons.pack(fill='x', pady=12)
        self.start_button = ttk.Button(buttons, text='Start server', command=self.start)
        self.start_button.pack(side='left')
        self.stop_button = ttk.Button(buttons, text='Stop server', command=self.stop, state='disabled')
        self.stop_button.pack(side='left', padx=8)
        ttk.Button(buttons, text='Copy device ID', command=lambda: self.copy(self.device.get())).pack(side='left')
        ttk.Button(buttons, text='Copy pairing key', command=lambda: self.copy(self.key.get())).pack(side='left', padx=8)
        ttk.Label(frame, textvariable=self.status, wraplength=660).pack(anchor='w')
        self.log = tk.Text(frame, height=6, state='disabled', wrap='word')
        self.log.pack(fill='both', expand=True, pady=8)
        ttk.Label(frame, text='Keep this app running and Windows awake. Closing the window stops B.').pack(anchor='w')
        root.protocol('WM_DELETE_WINDOW', self.quit)
        root.after(100, self.poll)

    def copy(self, text):
        self.root.clipboard_clear()
        self.root.clipboard_append(text)

    def start(self):
        try:
            agent = Agent(self.host.get().strip(), self.device.get().strip(), self.key.get().strip(), self.events.put)
            CONFIG.parent.mkdir(parents=True, exist_ok=True)
            CONFIG.write_text(json.dumps(dict(host=agent.host, device=agent.device, key=agent.key)), encoding='utf-8')
        except (OSError, ValueError) as exc:
            messagebox.showerror('Cannot start', str(exc))
            return
        self.start_button.config(state='disabled')
        self.stop_button.config(state='normal')
        for entry in self.entries:
            entry.config(state='disabled')
        def worker():
            async def run():
                self.loop = asyncio.get_running_loop()
                self.task = asyncio.current_task()
                await agent.run()
            try:
                asyncio.run(run())
            except asyncio.CancelledError:
                pass
            except Exception as exc:
                self.events.put(f'Server stopped: {exc}')
            finally:
                self.events.put(None)
        self.thread = threading.Thread(target=worker, daemon=True)
        self.thread.start()

    def stop(self):
        self.stop_button.config(state='disabled')
        self.status.set('Stopping…')
        # Poll again if Stop was pressed before the worker initialized its loop.
        if self.thread and self.thread.is_alive():
            if self.loop and self.task and not self.loop.is_closed():
                try:
                    self.loop.call_soon_threadsafe(self.task.cancel)
                except RuntimeError:
                    pass
                self.root.after(100, self.stop)
            else:
                self.root.after(50, self.stop)

    def poll(self):
        try:
            while True:
                event = self.events.get_nowait()
                if event is None:
                    self.loop = self.task = self.thread = None
                    self.status.set('Stopped')
                    self.start_button.config(state='normal')
                    self.stop_button.config(state='disabled')
                    for entry in self.entries:
                        entry.config(state='normal')
                else:
                    self.status.set(event)
                    self.log.config(state='normal')
                    self.log.insert('end', event + '\n')
                    if int(self.log.index('end-1c').split('.')[0]) > 200:
                        self.log.delete('1.0', '2.0')
                    self.log.see('end')
                    self.log.config(state='disabled')
        except queue.Empty:
            pass
        self.root.after(100, self.poll)

    def quit(self):
        if self.thread and self.thread.is_alive():
            self.stop()
            self.root.after(100, self.quit)
        else:
            self.root.destroy()


if __name__ == '__main__':
    root = tk.Tk()
    App(root)
    root.mainloop()
