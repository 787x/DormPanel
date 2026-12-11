"""Local Tk manager using the Bridge's existing CLI and server lock."""

from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
from queue import Empty, SimpleQueue
import sqlite3
import subprocess
import sys
import threading
import tkinter as tk
from tkinter import messagebox, simpledialog, ttk
from uuid import uuid4

import pystray
import qrcode
from PIL import Image, ImageDraw, ImageTk

from .cli import parser, private_write, run, server_lock


class Window:
    def __init__(self, window, root):
        self.window, self.root = window, root
        self.server = self.thread = None
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="bridge-admin")
        self.results = SimpleQueue()
        self.status = tk.StringVar(value="读取 Bridge 状态…")
        self.address = tk.StringVar()
        self.pairing = None
        self.qr_image = None
        self.pair_timeout = None
        self.tray = None
        window.title("DormPanel Agent Bridge")
        window.minsize(650, 560)
        window.protocol("WM_DELETE_WINDOW", self.hide)

        frame = ttk.Frame(window, padding=18)
        frame.pack(fill="both", expand=True)
        ttk.Label(frame, text="DormPanel Agent Bridge", font=("TkDefaultFont", 18)).pack(anchor="w")
        ttk.Label(frame, textvariable=self.status).pack(anchor="w", pady=(8, 2))
        ttk.Label(frame, textvariable=self.address).pack(anchor="w")
        process = ttk.Frame(frame)
        process.pack(fill="x", pady=(12, 8))
        for label, action in (
            ("初始化", self.initialize), ("启动", self.start), ("停止", self.stop),
            ("重启", lambda: self.stop(restart=True)), ("LAN / 证书", self.lan), ("配对二维码", self.make_pair),
        ):
            ttk.Button(process, text=label, command=action).pack(side="left")

        tabs = ttk.Notebook(frame)
        tabs.pack(fill="both", expand=True)
        devices = ttk.Frame(tabs, padding=8)
        tabs.add(devices, text="已配对设备")
        self.devices = ttk.Treeview(devices, columns=("id", "label", "ack"), show="headings", height=8)
        for key, title, width in (("id", "设备 ID", 290), ("label", "设备名称", 140), ("ack", "已读权限", 75)):
            self.devices.heading(key, text=title)
            self.devices.column(key, width=width)
        self.devices.pack(fill="both", expand=True)
        device_actions = ttk.Frame(devices)
        device_actions.pack(fill="x", pady=8)
        ttk.Button(device_actions, text="刷新", command=self.load_devices).pack(side="left")
        ttk.Button(device_actions, text="撤销设备", command=self.revoke).pack(side="left")
        ttk.Button(device_actions, text="项目权限", command=self.grant).pack(side="left")
        ttk.Button(device_actions, text="任务共享", command=self.share).pack(side="left")

        manage = ttk.Frame(tabs, padding=8)
        tabs.add(manage, text="Provider 与队列")
        controls = ttk.Frame(manage)
        controls.pack(fill="x")
        for label, action in (
            ("运行诊断", lambda: self.submit(["doctor"], self.show_result)),
            ("托管诊断", lambda: self.submit(["control-doctor"], self.show_result)),
            ("编辑采集与项目配置", self.edit_config),
            ("暂停队列", lambda: self.submit(["control-queue", "pause"], self.show_result)),
            ("恢复队列", lambda: self.submit(["control-queue", "resume"], self.show_result)),
        ):
            ttk.Button(controls, text=label, command=action).pack(side="left")
        hook = ttk.Frame(manage)
        hook.pack(fill="x", pady=8)
        ttk.Label(hook, text="Claude Hooks").pack(side="left", padx=(0, 8))
        for label, action in (("检查", "check"), ("安装", "install"), ("卸载", "uninstall")):
            ttk.Button(hook, text=label, command=lambda key=action:
                       self.submit(["claude-hooks", key], self.show_result)).pack(side="left")
        self.output = tk.Text(manage, height=12, wrap="word", state="disabled")
        self.output.pack(fill="both", expand=True)
        footer = ttk.Frame(frame)
        footer.pack(fill="x", pady=(12, 0))
        ttk.Label(footer, text=f"0.1.0 · {root}").pack(side="left")
        ttk.Button(footer, text="退出", command=self.quit).pack(side="right")
        if os.name == "nt" and getattr(sys, "frozen", False):
            ttk.Button(footer, text="登录时启动设置", command=self.configure_autostart).pack(side="right")
        self.install_tray()
        self.refresh()
        self.tick()

    def args(self, argv):
        return parser().parse_args(["--home", str(self.root), *argv])

    def submit(self, argv, on_done):
        self.submit_job(lambda: run(self.args(argv)), on_done)

    def submit_job(self, task, on_done):
        def execute():
            try:
                self.results.put((on_done, task()))
            except (OSError, ValueError, RuntimeError, KeyError, TypeError, sqlite3.Error):
                self.results.put((self.error, "操作未完成。请核对 Bridge 状态、工作目录及权限。"))
        self.pool.submit(execute)

    def error(self, text):
        messagebox.showerror("DormPanel Agent Bridge", text, parent=self.window)

    def tick(self):
        while True:
            try:
                callback, value = self.results.get_nowait()
            except Empty:
                break
            callback(value)
        if self.thread and self.thread.is_alive():
            self.status.set("本窗口管理 · " + ("正在运行" if self.server and self.server.started else "正在启动或停止"))
        elif self.thread:
            self.thread = self.server = None
            self.refresh()
        self.window.after(250, self.tick)

    def refresh(self):
        if not (self.root / "config.json").exists():
            self.status.set("尚未初始化")
            return
        def read():
            info = run(self.args(["info"]))
            try:
                with server_lock(self.root):
                    running = False
            except OSError:
                running = True
            return info, running
        def show(data):
            info, running = data
            self.address.set(f"{info['url']} · 主机 {info['hostId']}")
            if self.thread is None:
                self.status.set("已有 Bridge 实例 · 由启动方管理" if running else "Bridge 未运行")
        self.submit_job(read, show)
        self.load_devices()

    def initialize(self):
        self.submit(["init"], lambda _: self.refresh())

    def start(self):
        if self.thread is not None:
            return
        if not (self.root / "config.json").exists():
            self.error("请先初始化工作目录。")
            return
        def serve():
            try:
                run(self.args(["serve"]), server_created=lambda server: setattr(self, "server", server))
            except (OSError, ValueError, KeyError, TypeError, sqlite3.Error):
                self.results.put((self.error, "Bridge 无法启动。请检查是否已运行、端口是否可用及配置是否有效。"))
        self.thread = threading.Thread(target=serve, name="dormpanel-bridge")
        self.thread.start()

    def stop(self, restart=False, exit_window=False):
        if not self.thread:
            if exit_window:
                self.finish()
            elif restart:
                self.start()
            return
        if not self.server:
            self.error("Bridge 正在启动，请稍后再操作。")
            return
        if not messagebox.askyesno("停止 Bridge？", "正在运行的托管任务及权限请求可能中断。确定停止此窗口启动的 Bridge？", parent=self.window):
            return
        self.server.should_exit = True
        thread = self.thread
        def wait():
            if thread.is_alive():
                self.window.after(250, wait)
            else:
                self.thread = self.server = None
                if exit_window:
                    self.finish()
                elif restart:
                    self.start()
                else:
                    self.refresh()
        wait()

    def lan(self):
        if self.thread:
            self.error("请先停止 Bridge。")
            return
        address = simpledialog.askstring("更新 TLS 证书", "填入本机私网 IP 以开启 LAN；留空切换为仅本机。证书会更新，客户端须重新核对。", parent=self.window)
        if address is not None:
            self.submit(["renew-tls", *(["--lan", address.strip()] if address.strip() else ["--local-only"])],
                        lambda _: self.refresh())

    def make_pair(self):
        ack = messagebox.askyesnocancel("配对权限", "为新设备允许单独确认已读？选择「否」签发仅观察配对码。", parent=self.window)
        if ack is not None:
            self.submit(["pair", *(["--ack"] if ack else [])], self.show_pair)

    def show_pair(self, value):
        self.clear_pair()
        self.pairing = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
        popup = tk.Toplevel(self.window)
        popup.title("Bridge 一次配对窗口")
        self.pair_popup = popup
        popup.protocol("WM_DELETE_WINDOW", self.clear_pair)
        self.qr_image = ImageTk.PhotoImage(qrcode.make(self.pairing).get_image())
        ttk.Label(popup, image=self.qr_image).pack(padx=12, pady=12)
        ttk.Label(popup, text=value["sha256"], wraplength=400).pack(padx=12)
        ttk.Label(popup, text="短期配对资料 · 5 分钟有效").pack(pady=4)
        ttk.Button(popup, text="复制配对 JSON", command=self.copy_pair).pack(pady=8)
        self.pair_timeout = self.window.after(300_000, self.clear_pair)

    def copy_pair(self):
        if self.pairing:
            self.window.clipboard_clear()
            self.window.clipboard_append(self.pairing)

    def clear_pair(self):
        if self.pair_timeout is not None:
            self.window.after_cancel(self.pair_timeout)
            self.pair_timeout = None
        if self.pairing:
            try:
                if self.window.clipboard_get() == self.pairing:
                    self.window.clipboard_clear()
            except tk.TclError:
                pass
            self.pair_popup.destroy()
        self.pairing = self.qr_image = None

    def load_devices(self):
        self.submit(["clients"], self.show_devices)

    def show_devices(self, rows):
        self.devices.delete(*self.devices.get_children())
        for row in rows:
            self.devices.insert("", "end", iid=row["id"], values=(row["id"], row["label"], "允许" if row["ack"] else "无"))

    def revoke(self):
        if (selected := self.devices.selection()) and messagebox.askyesno("撤销设备", selected[0], parent=self.window):
            self.submit(["revoke", selected[0]], lambda _: self.load_devices())

    def grant(self):
        if not (selected := self.devices.selection()):
            return
        project = simpledialog.askstring("项目授权", "输入已配置的项目 ID。", parent=self.window)
        if not project:
            return
        scopes = simpledialog.askstring("替换项目权限", "以空格分隔 task_control、approval、session_content、git_write。留空撤销此项目权限。", parent=self.window)
        if scopes is not None:
            self.submit(["control-grant", selected[0], project, *scopes.split()], self.show_result)

    def share(self):
        if not (selected := self.devices.selection()):
            return
        task = simpledialog.askstring("共享管理", "输入托管任务 ID。", parent=self.window)
        if task:
            grant = messagebox.askyesnocancel("任务共享", "选「是」添加共享，选「否」收回共享。", parent=self.window)
            if grant is not None:
                self.submit(["control-share", task, selected[0], *([] if grant else ["--remove"])], self.show_result)

    def show_result(self, value):
        self.output.configure(state="normal")
        self.output.delete("1.0", "end")
        self.output.insert("1.0", json.dumps(value, ensure_ascii=False, indent=2))
        self.output.configure(state="disabled")

    def edit_config(self):
        if self.thread:
            self.error("请先停止 Bridge。")
            return
        path = self.root / "config.json"
        try:
            original = path.read_text(encoding="utf-8")
            current = json.loads(original)
        except (OSError, ValueError):
            self.error("请先初始化有效的 Bridge 配置。")
            return
        editor = tk.Toplevel(self.window)
        editor.title("采集、隐私、托管与项目配置")
        ttk.Label(editor, text="编辑 JSON。TLS 及监听配置请使用 LAN / 证书。").pack(padx=12, pady=8)
        text = tk.Text(editor, width=84, height=24, undo=True)
        text.insert("1.0", json.dumps({key: current.get(key) for key in (
            "adapters", "publicLabels", "hostLabel", "managed", "gitProjects") if key in current}, ensure_ascii=False, indent=2))
        text.pack(fill="both", expand=True, padx=12)
        def save():
            def write():
                updates = json.loads(value)
                keys = {"adapters", "publicLabels", "hostLabel", "managed", "gitProjects"}
                if not isinstance(updates, dict) or updates.keys() - keys:
                    raise ValueError("invalid keys")
                with server_lock(self.root):
                    if path.read_text(encoding="utf-8") != original:
                        raise ValueError("configuration changed")
                    pending = self.root / (".config-" + uuid4().hex)
                    private_write(pending, json.dumps({key: item for key, item in current.items() if key not in keys} |
                                                     updates, ensure_ascii=False, indent=2).encode())
                    os.replace(pending, path)
            value = text.get("1.0", "end")
            self.submit_job(write, lambda _: editor.destroy())
        ttk.Button(editor, text="保存", command=save).pack(pady=8)

    def install_tray(self):
        if os.name != "nt":
            return
        icon = Image.new("RGB", (64, 64), "#1b2b48")
        drawing = ImageDraw.Draw(icon)
        drawing.rounded_rectangle((12, 14, 52, 50), radius=8, outline="#d7e9ff", width=4)
        drawing.ellipse((26, 25, 38, 37), fill="#86d3bf")
        self.tray = pystray.Icon("DormPanel Agent Bridge", icon, menu=pystray.Menu(
            pystray.MenuItem("显示窗口", lambda: self.results.put((lambda _: self.window.deiconify(), None)), default=True),
            pystray.MenuItem("退出", lambda: self.results.put((lambda _: self.quit(), None))),
        ))
        self.tray.run_detached()

    def configure_autostart(self):
        import winreg

        subkey = r"Software\Microsoft\Windows\CurrentVersion\Run"
        name = "DormPanelAgentBridge"
        enabled = messagebox.askyesnocancel("用户级自动启动", "登录 Windows 时从托盘自动启动 Bridge？「否」关闭自动启动。", parent=self.window)
        if enabled is None:
            return
        def write():
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, subkey) as key:
                if enabled:
                    command = subprocess.list2cmdline([sys.executable, "--home", str(self.root), "desktop", "--start-hidden"])
                    winreg.SetValueEx(key, name, 0, winreg.REG_SZ, command)
                else:
                    try:
                        winreg.DeleteValue(key, name)
                    except FileNotFoundError:
                        pass
            return {"autoStart": enabled}
        self.submit_job(write, self.show_result)

    def hide(self):
        self.clear_pair()
        if self.tray:
            self.window.withdraw()
        else:
            self.quit()

    def quit(self):
        self.stop(exit_window=True)

    def finish(self):
        self.clear_pair()
        if self.tray:
            self.tray.stop()
        self.pool.shutdown(wait=False, cancel_futures=True)
        self.window.destroy()


def open_window(root: Path, start_hidden=False):
    window = tk.Tk()
    manager = Window(window, root)
    if start_hidden and manager.tray:
        window.withdraw()
        window.after_idle(manager.start)
    window.mainloop()
