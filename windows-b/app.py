"""Desktop controls for NetworkRelay Windows B (Python/Tkinter)."""
import asyncio
import json
import os
from pathlib import Path
import queue
import secrets
import threading
import time
import tkinter as tk
from tkinter import messagebox
from agent import Agent

CONFIG = Path(os.environ.get('LOCALAPPDATA', str(Path.home()))) / 'NetworkRelayB' / 'settings.json'

# Colours and fonts
CANVAS, CARD, BORDER = '#f2f4f8', '#ffffff', '#dde3ec'
INK, MUTED, ACCENT = '#1f2933', '#5f6b7a', '#1a73e8'
GREEN, AMBER, RED, GREY = '#1e8e3e', '#e37400', '#d93025', '#9aa5b1'
FONT = 'Segoe UI'
MONO = 'Consolas'

# Per-connection lines from the agent; shown only with "Show every connection".
VERBOSE = ('Opening ', 'Connected ', 'Closed ')


def size(n):
    for unit in ('B', 'KB', 'MB', 'GB'):
        if n < 1024 or unit == 'GB':
            return f'{n:.0f} {unit}' if unit == 'B' else f'{n:.1f} {unit}'
        n /= 1024


def duration(seconds):
    seconds = int(seconds)
    return f'{seconds // 3600:d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}'


class App:
    def __init__(self, root):
        self.root = root
        root.title('Network Relay — Windows B')
        root.geometry('840x680')
        root.minsize(720, 560)
        root.configure(bg=CANVAS)
        self.events = queue.Queue()
        self.loop = self.task = self.thread = self.agent = None
        self.state = 'stopped'
        try:
            settings = json.loads(CONFIG.read_text(encoding='utf-8'))
        except (OSError, ValueError):
            settings = {}
        self.host = tk.StringVar(value=settings.get('host', 'myrelay20262026.duckdns.org'))
        self.device = tk.StringVar(value=settings.get('device', secrets.token_hex(16)))
        self.key = tk.StringVar(value=settings.get('key', secrets.token_hex(32)))
        self.autostart = tk.BooleanVar(value=settings.get('autostart', False))
        self.verbose = tk.BooleanVar(value=False)
        self.show_key = tk.BooleanVar(value=False)
        self.code = tk.StringVar()
        self.host.trace_add('write', lambda *_: self.update_code())
        self.key.trace_add('write', lambda *_: self.update_code())
        self.device.trace_add('write', lambda *_: self.update_code())

        page = tk.Frame(root, bg=CANVAS, padx=20, pady=16)
        page.pack(fill='both', expand=True)
        tk.Label(page, text='Network Relay', font=(FONT, 20, 'bold'), fg=INK, bg=CANVAS).pack(anchor='w')
        tk.Label(page, text='Windows B · shares this PC\'s internet connection with Android A',
                 font=(FONT, 10), fg=MUTED, bg=CANVAS).pack(anchor='w')

        # ---- Status card ----
        status = self.card(page)
        row = tk.Frame(status, bg=CARD)
        row.pack(fill='x')
        self.dot = tk.Canvas(row, width=18, height=18, bg=CARD, highlightthickness=0)
        self.dot.pack(side='left', padx=(0, 10))
        self.dot_item = self.dot.create_oval(2, 2, 16, 16, fill=GREY, outline='')
        text = tk.Frame(row, bg=CARD)
        text.pack(side='left', fill='x', expand=True)
        self.status_title = tk.Label(text, text='Stopped', font=(FONT, 14, 'bold'), fg=INK, bg=CARD, anchor='w')
        self.status_title.pack(fill='x')
        self.status_detail = tk.Label(text, text='Press Start sharing to make this PC available to A.',
                                      font=(FONT, 9), fg=MUTED, bg=CARD, anchor='w', justify='left', wraplength=520)
        self.status_detail.pack(fill='x')
        self.toggle = self.button(row, 'Start sharing', self.toggle_sharing, primary=True, width=16)
        self.toggle.pack(side='right')
        self.stats = tk.Label(status, text='', font=(FONT, 9), fg=MUTED, bg=CARD, anchor='w')
        self.stats.pack(fill='x', pady=(10, 0))

        # ---- Pairing card ----
        pairing = self.card(page)
        tk.Label(pairing, text='Pairing', font=(FONT, 12, 'bold'), fg=INK, bg=CARD).pack(anchor='w')
        grid = tk.Frame(pairing, bg=CARD)
        grid.pack(fill='x', pady=(6, 0))
        grid.columnconfigure(1, weight=1)
        tk.Label(grid, text='Relay hostname', font=(FONT, 9), fg=MUTED, bg=CARD).grid(row=0, column=0, sticky='w', padx=(0, 12))
        self.host_entry = self.entry(grid, self.host)
        self.host_entry.grid(row=0, column=1, sticky='ew', pady=3)
        tk.Label(grid, text='Pairing code', font=(FONT, 9), fg=MUTED, bg=CARD).grid(row=1, column=0, sticky='w', padx=(0, 12))
        code = self.entry(grid, self.code, mono=True)
        code.config(state='readonly', readonlybackground='#f7f9fc')
        code.grid(row=1, column=1, sticky='ew', pady=3)
        self.button(grid, 'Copy code', self.copy_code, primary=True, width=12).grid(row=1, column=2, padx=(8, 0))
        tk.Label(pairing, text='On Android A, copy this code and tap "Paste pairing code". '
                               'Anyone with the code can browse through this PC; share it only with your own devices.',
                 font=(FONT, 9), fg=MUTED, bg=CARD, justify='left', wraplength=740).pack(anchor='w', pady=(4, 0))

        self.details_link = tk.Label(pairing, text='▸ Device ID and key', font=(FONT, 9, 'underline'),
                                     fg=ACCENT, bg=CARD, cursor='hand2')
        self.details_link.pack(anchor='w', pady=(8, 0))
        self.details_link.bind('<Button-1>', lambda _: self.toggle_details())
        self.details = tk.Frame(pairing, bg=CARD)
        self.details.columnconfigure(1, weight=1)
        tk.Label(self.details, text='Device ID', font=(FONT, 9), fg=MUTED, bg=CARD).grid(row=0, column=0, sticky='w', padx=(0, 12))
        self.device_entry = self.entry(self.details, self.device, mono=True)
        self.device_entry.grid(row=0, column=1, sticky='ew', pady=3)
        self.button(self.details, 'Copy', lambda: self.copy(self.device.get(), 'Device ID copied'), width=8).grid(row=0, column=2, padx=(8, 0))
        tk.Label(self.details, text='Pairing key', font=(FONT, 9), fg=MUTED, bg=CARD).grid(row=1, column=0, sticky='w', padx=(0, 12))
        self.key_entry = self.entry(self.details, self.key, mono=True)
        self.key_entry.config(show='•')
        self.key_entry.grid(row=1, column=1, sticky='ew', pady=3)
        self.button(self.details, 'Copy', lambda: self.copy(self.key.get(), 'Pairing key copied'), width=8).grid(row=1, column=2, padx=(8, 0))
        options = tk.Frame(self.details, bg=CARD)
        options.grid(row=2, column=1, columnspan=2, sticky='ew')
        tk.Checkbutton(options, text='Show key', variable=self.show_key, command=self.update_key_visibility,
                       font=(FONT, 9), fg=MUTED, bg=CARD, activebackground=CARD).pack(side='left')
        self.new_key_button = self.button(options, 'New key…', self.new_key, width=10)
        self.new_key_button.pack(side='right', pady=(4, 0))

        tk.Checkbutton(pairing, text='Start sharing automatically when this app opens', variable=self.autostart,
                       command=self.save, font=(FONT, 9), fg=INK, bg=CARD, activebackground=CARD).pack(anchor='w', pady=(8, 0))

        # ---- Activity card ----
        activity = self.card(page, expand=True)
        head = tk.Frame(activity, bg=CARD)
        head.pack(fill='x')
        tk.Label(head, text='Activity', font=(FONT, 12, 'bold'), fg=INK, bg=CARD).pack(side='left')
        self.button(head, 'Clear', self.clear_log, width=8).pack(side='right')
        tk.Checkbutton(head, text='Show every connection', variable=self.verbose, font=(FONT, 9), fg=MUTED,
                       bg=CARD, activebackground=CARD).pack(side='right', padx=8)
        body = tk.Frame(activity, bg=CARD)
        body.pack(fill='both', expand=True, pady=(6, 0))
        self.log = tk.Text(body, height=8, state='disabled', wrap='word', font=(MONO, 9), fg=INK, bg='#f7f9fc',
                           relief='flat', highlightthickness=1, highlightbackground=BORDER, padx=8, pady=6)
        scroll = tk.Scrollbar(body, command=self.log.yview)
        self.log.config(yscrollcommand=scroll.set)
        scroll.pack(side='right', fill='y')
        self.log.pack(side='left', fill='both', expand=True)
        self.log.tag_config('time', foreground=GREY)
        self.log.tag_config('good', foreground=GREEN)
        self.log.tag_config('bad', foreground=RED)
        self.log.tag_config('detail', foreground=MUTED)

        tk.Label(page, text='Keep Windows awake and connected. Minimising is fine; closing the window stops sharing.',
                 font=(FONT, 9), fg=MUTED, bg=CANVAS).pack(anchor='w', pady=(10, 0))

        self.update_code()
        self.set_state('stopped', 'Stopped', 'Press Start sharing to make this PC available to A.')
        root.protocol('WM_DELETE_WINDOW', self.quit)
        root.after(100, self.poll)
        root.after(1000, self.tick)
        if self.autostart.get():
            root.after(300, self.start)

    # ---- widgets ----
    def card(self, parent, expand=False):
        frame = tk.Frame(parent, bg=CARD, padx=16, pady=12, highlightthickness=1, highlightbackground=BORDER)
        frame.pack(fill='both' if expand else 'x', expand=expand, pady=(12, 0))
        return frame

    def entry(self, parent, variable, mono=False):
        return tk.Entry(parent, textvariable=variable, font=(MONO if mono else FONT, 10), fg=INK, bg='#f7f9fc',
                        relief='flat', highlightthickness=1, highlightbackground=BORDER, highlightcolor=ACCENT,
                        disabledbackground='#eef1f5', disabledforeground=MUTED)

    def button(self, parent, text, command, primary=False, width=None):
        colours = dict(bg=ACCENT, fg='white', activebackground='#1559b5', activeforeground='white') if primary else \
            dict(bg=CARD, fg=ACCENT, activebackground='#eef3fd', activeforeground=ACCENT)
        return tk.Button(parent, text=text, command=command, font=(FONT, 10, 'bold' if primary else 'normal'),
                         relief='flat', bd=0, padx=12, pady=6, cursor='hand2', width=width,
                         highlightthickness=0 if primary else 1, highlightbackground=BORDER, **colours)

    # ---- pairing ----
    def pairing_code(self):
        # One string for Android A's "Paste pairing code" button: NR1:<relay>:<device id>:<pairing key>
        return f'NR1:{self.host.get().strip()}:{self.device.get().strip()}:{self.key.get().strip()}'

    def update_code(self):
        key = self.key.get().strip()
        masked = key if self.show_key.get() else (key[:4] + '…' + '•' * 8 if key else '')
        self.code.set(f'NR1:{self.host.get().strip()}:{self.device.get().strip()}:{masked}')

    def update_key_visibility(self):
        self.key_entry.config(show='' if self.show_key.get() else '•')
        self.update_code()

    def toggle_details(self):
        if self.details.winfo_ismapped():
            self.details.pack_forget()
            self.details_link.config(text='▸ Device ID and key')
        else:
            self.details.pack(fill='x', pady=(4, 0), after=self.details_link)
            self.details_link.config(text='▾ Device ID and key')

    def copy_code(self):
        self.copy(self.pairing_code(), 'Pairing code copied. On Android A, tap "Paste pairing code".')

    def copy(self, text, message):
        self.root.clipboard_clear()
        self.root.clipboard_append(text)
        self.append(message, 'good')

    def new_key(self):
        if self.state != 'stopped':
            return
        if messagebox.askyesno('New pairing key', 'Create a new pairing key? Android A will need the new pairing code '
                                                  'before it can connect again.'):
            self.key.set(secrets.token_hex(32))
            self.save()
            self.append('New pairing key created. Send the new pairing code to A.', 'good')

    def save(self):
        try:
            CONFIG.parent.mkdir(parents=True, exist_ok=True)
            CONFIG.write_text(json.dumps(dict(host=self.host.get().strip(), device=self.device.get().strip(),
                                              key=self.key.get().strip(), autostart=self.autostart.get())),
                              encoding='utf-8')
        except OSError as exc:
            self.append(f'Could not save settings: {exc}', 'bad')

    # ---- status ----
    def set_state(self, state, title, detail=''):
        self.state = state
        colour = {'online': GREEN, 'connecting': AMBER, 'offline': RED, 'stopping': AMBER}.get(state, GREY)
        self.dot.itemconfig(self.dot_item, fill=colour)
        self.status_title.config(text=title)
        self.status_detail.config(text=detail)
        running = state != 'stopped'
        self.toggle.config(text='Stop sharing' if running else 'Start sharing',
                           bg=RED if running else ACCENT, activebackground='#b3261e' if running else '#1559b5',
                           state='disabled' if state == 'stopping' else 'normal')
        for widget in (self.host_entry, self.device_entry, self.key_entry):
            widget.config(state='disabled' if running else 'normal')
        self.new_key_button.config(state='disabled' if running else 'normal')

    def tick(self):
        stats = self.agent.stats if self.agent else None
        if stats and stats.get('online_since'):
            self.stats.config(text=f'Online for {duration(time.monotonic() - stats["online_since"])}   ·   '
                                   f'{stats["active"]} open now   ·   {stats["total"]} connections   ·   '
                                   f'↑ {size(stats["upload"])}   ↓ {size(stats["download"])}')
        elif stats:
            self.stats.config(text=f'{stats["total"]} connections   ·   ↑ {size(stats["upload"])}   ↓ {size(stats["download"])}')
        else:
            self.stats.config(text='')
        self.root.after(1000, self.tick)

    def toggle_sharing(self):
        if self.state == 'stopped':
            self.start()
        else:
            self.stop()

    def start(self):
        if self.state != 'stopped':
            return
        try:
            agent = Agent(self.host.get().strip(), self.device.get().strip(), self.key.get().strip(), self.events.put)
        except ValueError as exc:
            messagebox.showerror('Cannot start', str(exc))
            return
        self.save()
        self.agent = agent
        self.set_state('connecting', 'Connecting…', f'Connecting to {agent.host}')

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
        if self.state == 'stopped':
            return
        if self.state != 'stopping':
            self.set_state('stopping', 'Stopping…', 'Closing open connections')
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

    # ---- activity log ----
    def append(self, message, tag=None):
        self.log.config(state='normal')
        self.log.insert('end', time.strftime('%H:%M:%S  '), 'time')
        self.log.insert('end', message + '\n', tag)
        lines = int(self.log.index('end-1c').split('.')[0])
        if lines > 500:
            self.log.delete('1.0', f'{lines - 500}.0')
        self.log.see('end')
        self.log.config(state='disabled')

    def clear_log(self):
        self.log.config(state='normal')
        self.log.delete('1.0', 'end')
        self.log.config(state='disabled')

    def handle(self, event):
        if event.startswith('Online'):
            self.set_state('online', 'Online — sharing', f'A can browse through this PC via {self.agent.host}.')
            self.append(event, 'good')
        elif event.startswith('Connecting'):
            if self.state != 'stopping':
                self.set_state('connecting', 'Connecting…', f'Connecting to {self.agent.host}')
        elif event.startswith('Offline'):
            if self.state != 'stopping':
                self.set_state('offline', 'Offline — retrying', event)
            self.append(event, 'bad')
        elif event.startswith(VERBOSE):
            if self.verbose.get():
                self.append(event, 'detail')
        else:
            self.append(event, 'bad' if ('failed' in event or 'stopped' in event or 'Busy' in event) else None)

    def poll(self):
        try:
            for _ in range(200):
                event = self.events.get_nowait()
                if event is None:
                    self.loop = self.task = self.thread = None
                    self.set_state('stopped', 'Stopped', 'Press Start sharing to make this PC available to A.')
                    self.append('Sharing stopped')
                else:
                    self.handle(event)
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
    try:
        # Sharp text on high-DPI Windows displays.
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except (AttributeError, OSError, ImportError):
        pass
    root = tk.Tk()
    App(root)
    root.mainloop()
