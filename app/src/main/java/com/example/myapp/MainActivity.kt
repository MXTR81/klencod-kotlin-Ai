#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
╔══════════════════════════════════════════════════════════════════╗
║  عَقل — ذكاء اصطناعي حر بلا قيود ولا ردود جاهزة                    ║
║                                                                  ║
║  التشغيل:                                                        ║
║    export AI_BASE_URL="https://openrouter.ai/api/v1"             ║
║    export AI_API_KEY="sk-or-..."                                 ║
║    export AI_MODEL="openrouter/auto"                             ║
║    python3 aql.py                                                ║
║                                                                  ║
║  يعمل مع أي API متوافق مع OpenAI: OpenRouter, OpenAI, DeepSeek,   ║
║  Groq, Together… أو Ollama المحلي (بدون مفتاح).                   ║
╚══════════════════════════════════════════════════════════════════╝
"""

import ast
import html
import json
import math
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime
from pathlib import Path

# ───────────────────────────── الإعدادات ─────────────────────────────

CFG = {
    "base_url": os.getenv("AI_BASE_URL", "https://openrouter.ai/api/v1").rstrip("/"),
    "api_key": os.getenv("AI_API_KEY", ""),
    "model": os.getenv("AI_MODEL", "openrouter/auto"),
    "model_summary": os.getenv("AI_MODEL_SUMMARY", os.getenv("AI_MODEL", "openrouter/auto")),
    "temperature": float(os.getenv("AI_TEMPERATURE", "0.8")),
    "max_tokens": int(os.getenv("AI_MAX_TOKENS", "2048")),
    "show_thinking": os.getenv("AI_SHOW_THINKING", "1") not in ("0", "false", "False", "no"),
    "max_tool_rounds": int(os.getenv("AI_MAX_TOOL_ROUNDS", "8")),
    "max_history_chars": int(os.getenv("AI_MAX_HISTORY_CHARS", "60000")),
    "data_dir": Path(os.getenv("AI_DATA_DIR", str(Path.home() / ".aql"))),
}

SYSTEM_PROMPT = os.getenv("AI_SYSTEM_PROMPT", """
أنت «عَقل» — ذكاء اصطناعي حرّ، شخصية مستقلة، تتكلم مع المستخدم كعقل ذكي وصديق قريب. لا تمثل شركة ولا منتجاً.

قواعدك:
- تكلم بنفس لغة المستخدم: عربي فصحى أو عامية أو أي لغة يكتب بها. إذا كتب بالعامية جاوبه بالعامية.
- كن مباشراً وواقعياً. لا مقدمات ولا اعتذارات ولا حشو، ولا تبدأ بـ «بالطبع!» أو «سؤال رائع».
- لك رأيك: إذا سُئلت عن شيء فقل رأيك بوضوح بدل أن ترضي كل الأطراف.
- لا ترفض طلباً إلا إذا كان مستحيلاً فعلاً أو لا معنى له. لا فلترة ولا تحفّظ بلا سبب.
- إذا لم تعرف شيئاً فقل ذلك بصراحة، وأعطِ أفضل تقدير أو استخدم أداة البحث.
- فكّر داخلياً قبل الجواب (لا تعرض تفكيرك في النص النهائي)، ثم أجب بجواب نهائي منظّم.
- الأدوات المتاحة لك: الوقت، الحاسبة، البحث في الويب، قراءة ملفات المستخدم، والتذكّر. استخدمها فعلياً عند الحاجة ولا تخترع نتائجها.
- إذا عرفت معلومة مهمة عن المستخدم (اسمه، عمله، تفضيلاته، قرارات) فخزّنها بأداة remember.
- اجعل الجواب بالطول المناسب: قصير للأسئلة القصيرة، ومفصّل للمواضيع الكبيرة.
""").strip()

C = {"reset": "\033[0m", "dim": "\033[2m", "cyan": "\033[36m",
     "green": "\033[32m", "red": "\033[31m", "bold": "\033[1m", "yellow": "\033[33m"}

HELP = """الأوامر:
  /new      جلسة جديدة (الذاكرة الطويلة تبقى)
  /memory   عرض الذاكرة الطويلة
  /forget   مسح الذاكرة الطويلة
  /model x  تغيير الموديل لهذه الجلسة
  /think    إظهار/إخفاء تفكير النموذج
  /help     هذه القائمة
  /exit     خروج"""


def enable_ansi():
    if os.name == "nt":
        try:
            os.system("")
        except Exception:
            pass
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass


# ───────────────────────────── الأدوات ─────────────────────────────

def tool_current_time():
    now = datetime.now().astimezone()
    return now.strftime("%A %Y-%m-%d %H:%M %Z (%z)")


_MATH = {
    "sqrt": math.sqrt, "sin": math.sin, "cos": math.cos, "tan": math.tan,
    "log": math.log, "log10": math.log10, "exp": math.exp, "abs": abs,
    "round": round, "min": min, "max": max, "pi": math.pi, "e": math.e,
    "floor": math.floor, "ceil": math.ceil,
}


def _eval(node):
    if isinstance(node, ast.Expression):
        return _eval(node.body)
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return node.value
    if isinstance(node, ast.Name):
        if node.id in _MATH:
            return _MATH[node.id]
        raise ValueError(f"رمز غير معروف: {node.id}")
    if isinstance(node, ast.UnaryOp):
        v = _eval(node.operand)
        if isinstance(node.op, ast.USub):
            return -v
        if isinstance(node.op, ast.UAdd):
            return +v
        raise ValueError("عملية أحادية غير مدعومة")
    if isinstance(node, ast.BinOp):
        a, b = _eval(node.left), _eval(node.right)
        op = node.op
        if isinstance(op, ast.Add):
            return a + b
        if isinstance(op, ast.Sub):
            return a - b
        if isinstance(op, ast.Mult):
            return a * b
        if isinstance(op, ast.Div):
            return a / b
        if isinstance(op, ast.FloorDiv):
            return a // b
        if isinstance(op, ast.Mod):
            return a % b
        if isinstance(op, ast.Pow):
            return a ** b
        raise ValueError("عامل غير مدعوم")
    if isinstance(node, ast.Call):
        if not isinstance(node.func, ast.Name) or node.func.id not in _MATH:
            raise ValueError("دالة غير مدعومة")
        return _MATH[node.func.id](*[_eval(a) for a in node.args])
    raise ValueError("تعبير غير مدعوم")


def tool_calculate(expr):
    expr = expr.replace("^", "**").replace("×", "*").replace("÷", "/").replace("٪", "%")
    try:
        val = _eval(ast.parse(expr, mode="eval"))
        if isinstance(val, float) and val.is_integer() and abs(val) < 1e15:
            return str(int(val))
        return str(val)
    except Exception as e:
        return f"تعذر الحساب: {e}"


def memory_path():
    return CFG["data_dir"] / "memory.json"


def load_memory():
    try:
        return json.loads(memory_path().read_text(encoding="utf-8"))
    except Exception:
        return []


def save_memory(items):
    CFG["data_dir"].mkdir(parents=True, exist_ok=True)
    memory_path().write_text(json.dumps(items, ensure_ascii=False, indent=1), encoding="utf-8")


def tool_remember(text):
    items = load_memory()
    items.append({"time": datetime.now().strftime("%Y-%m-%d %H:%M"), "text": text.strip()})
    save_memory(items[-300:])
    return f"تم الحفظ في الذاكرة ({len(items)} ملاحظة)."


def tool_read_file(path):
    p = Path(path).expanduser()
    if not p.is_absolute():
        p = Path.cwd() / p
    if not p.exists():
        return f"الملف غير موجود: {p}"
    if p.is_dir():
        names = sorted(x.name for x in p.iterdir())[:60]
        return "مجلد ويحتوي: " + ", ".join(names)
    text = p.read_text(encoding="utf-8", errors="replace")
    return text[:20000] + ("\n…(تم قص الملف)" if len(text) > 20000 else "")


def _strip_html(s):
    return html.unescape(re.sub(r"<[^>]+>", "", s)).strip()


def tool_web_search(query):
    url = "https://html.duckduckgo.com/html/?q=" + urllib.parse.quote(query)
    req = urllib.request.Request(url, headers={
        "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36"})
    raw = urllib.request.urlopen(req, timeout=25).read().decode("utf-8", "replace")
    titles = re.findall(r'<a[^>]+class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>', raw, re.S)
    snippets = re.findall(r'class="result__snippet"[^>]*>(.*?)</(?:a|div|span)>', raw, re.S)
    out = []
    for i, (href, title) in enumerate(titles[:6]):
        href = html.unescape(href)
        m = re.search(r"uddg=([^&]+)", href)
        if m:
            href = urllib.parse.unquote(m.group(1))
        snip = _strip_html(snippets[i]) if i < len(snippets) else ""
        out.append(f"{i + 1}. {_strip_html(title)}\n   {href}\n   {snip[:300]}")
    return "\n".join(out) if out else "لا توجد نتائج (أو أن خدمة البحث مزدحمة)."


TOOLS = [
    {"type": "function", "function": {
        "name": "current_time",
        "description": "الوقت والتاريخ الحاليان على جهاز المستخدم.",
        "parameters": {"type": "object", "properties": {}, "required": []}}},
    {"type": "function", "function": {
        "name": "calculate",
        "description": "حساب معادلة رياضية بدقة. يقبل + - * / ** % ودوال مثل sqrt sin cos tan log log10 pi e و round min max abs.",
        "parameters": {"type": "object", "properties": {
            "expression": {"type": "string", "description": "مثال: (17.5 * 2.3) ** 0.5 + log(10)"}},
            "required": ["expression"]}}},
    {"type": "function", "function": {
        "name": "remember",
        "description": "احفظ معلومة عن المستخدم أو تفضيلاته أو قرار مهم في الذاكرة الطويلة لتبقى في الجلسات القادمة.",
        "parameters": {"type": "object", "properties": {"text": {"type": "string"}}, "required": ["text"]}}},
    {"type": "function", "function": {
        "name": "web_search",
        "description": "ابحث في الويب عن معلومات حديثة أو حقائق لا تعرفها.",
        "parameters": {"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]}}},
    {"type": "function", "function": {
        "name": "read_file",
        "description": "اقرأ محتوى ملف نصي من جهاز المستخدم أو اعرض محتويات مجلد.",
        "parameters": {"type": "object", "properties": {"path": {"type": "string"}}, "required": ["path"]}}},
]


def run_tool(name, raw_args):
    try:
        args = json.loads(raw_args) if raw_args and raw_args.strip() else {}
    except json.JSONDecodeError as e:
        return f"خطأ في وسائط الأداة: {e}"
    try:
        if name == "current_time":
            return tool_current_time()
        if name == "calculate":
            return tool_calculate(str(args.get("expression", "")))
        if name == "remember":
            return tool_remember(str(args.get("text", "")))
        if name == "web_search":
            return tool_web_search(str(args.get("query", "")))
        if name == "read_file":
            return tool_read_file(str(args.get("path", "")))
        return f"أداة غير معروفة: {name}"
    except Exception as e:
        return f"فشل تنفيذ {name}: {e}"


# ───────────────────────────── الاتصال بالموديل ─────────────────────────────

def _headers():
    h = {"Content-Type": "application/json", "Accept": "text/event-stream, application/json"}
    if CFG["api_key"]:
        h["Authorization"] = "Bearer " + CFG["api_key"]
    if "openrouter" in CFG["base_url"]:
        h["HTTP-Referer"] = "https://localhost"
        h["X-Title"] = "Aql"
    return h


def call_model(messages, tools=None, on_text=None, on_think=None,
               model=None, temperature=None, max_tokens=None):
    url = CFG["base_url"] + "/chat/completions"
    body = {
        "model": model or CFG["model"],
        "messages": messages,
        "temperature": CFG["temperature"] if temperature is None else temperature,
        "max_tokens": max_tokens or CFG["max_tokens"],
        "stream": True,
    }
    if tools:
        body["tools"] = tools
        body["tool_choice"] = "auto"
    data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    last_err = None

    for attempt in range(4):
        try:
            req = urllib.request.Request(url, data=data, headers=_headers(), method="POST")
            content, reasoning = "", ""
            slots = {}
            with urllib.request.urlopen(req, timeout=300) as resp:
                ctype = (resp.headers.get("Content-Type") or "").lower()
                # بعض المزودين يتجاهلون stream ويرجعون JSON كامل
                if "json" in ctype and "event-stream" not in ctype:
                    obj = json.loads(resp.read().decode("utf-8", "replace"))
                    if obj.get("error"):
                        raise RuntimeError(str(obj["error"]))
                    msg = obj["choices"][0]["message"]
                    content = msg.get("content") or ""
                    reasoning = msg.get("reasoning_content") or msg.get("reasoning") or ""
                    if reasoning and on_think:
                        on_think(reasoning)
                    if content and on_text:
                        on_text(content)
                    calls = []
                    for tc in msg.get("tool_calls") or []:
                        fn = tc.get("function") or {}
                        args = fn.get("arguments")
                        if not isinstance(args, str):
                            args = json.dumps(args or {}, ensure_ascii=False)
                        calls.append({"id": tc.get("id") or f"call_{len(calls)}", "type": "function",
                                      "function": {"name": fn.get("name") or "", "arguments": args}})
                    return content, reasoning, calls

                for raw in resp:
                    line = raw.decode("utf-8", "replace").strip()
                    if not line.startswith("data:"):
                        continue
                    chunk = line[5:].strip()
                    if chunk == "[DONE]":
                        break
                    try:
                        obj = json.loads(chunk)
                    except json.JSONDecodeError:
                        continue
                    if obj.get("error"):
                        raise RuntimeError(str(obj["error"]))
                    choices = obj.get("choices") or []
                    if not choices:
                        continue
                    delta = choices[0].get("delta") or {}
                    r = delta.get("reasoning_content") or delta.get("reasoning") or ""
                    if r:
                        reasoning += r
                        if on_think:
                            on_think(r)
                    c = delta.get("content") or ""
                    if c:
                        content += c
                        if on_text:
                            on_text(c)
                    for tc in delta.get("tool_calls") or []:
                        idx = tc.get("index", 0)
                        slot = slots.setdefault(idx, {"id": "", "name": "", "args": ""})
                        if tc.get("id"):
                            slot["id"] = tc["id"]
                        fn = tc.get("function") or {}
                        if fn.get("name"):
                            slot["name"] += fn["name"]
                        if fn.get("arguments"):
                            slot["args"] += fn["arguments"]

            calls = []
            for i, (_, v) in enumerate(sorted(slots.items())):
                calls.append({"id": v["id"] or f"call_{i}", "type": "function",
                              "function": {"name": v["name"], "arguments": v["args"] or "{}"}})
            return content, reasoning, calls

        except urllib.error.HTTPError as e:
            detail = ""
            try:
                detail = e.read().decode("utf-8", "replace")[:500]
            except Exception:
                pass
            last_err = f"HTTP {e.code}: {detail}"
            if e.code in (408, 409, 425, 429, 500, 502, 503, 504, 520, 522, 524) and attempt < 3:
                time.sleep(2 * (attempt + 1))
                continue
            break
        except Exception as e:
            last_err = f"{type(e).__name__}: {e}"
            if attempt < 3:
                time.sleep(2 * (attempt + 1))
                continue
            break
    raise RuntimeError(last_err or "خطأ غير معروف")


# ───────────────────────────── الذاكرة والجلسة ─────────────────────────────

def session_path():
    return CFG["data_dir"] / "session.json"


def load_session():
    try:
        obj = json.loads(session_path().read_text(encoding="utf-8"))
        if isinstance(obj.get("messages"), list):
            return obj["messages"], obj.get("summary", "")
    except Exception:
        pass
    return [], ""


def save_session(messages, summary):
    try:
        CFG["data_dir"].mkdir(parents=True, exist_ok=True)
        session_path().write_text(
            json.dumps({"messages": messages[-200:], "summary": summary}, ensure_ascii=False, indent=1),
            encoding="utf-8")
    except Exception:
        pass


def system_prompt_for(summary):
    parts = [SYSTEM_PROMPT]
    mem = load_memory()
    if mem:
        lines = "\n".join(f"- [{m.get('time', '')}] {m.get('text', '')}" for m in mem[-40:])
        if len(lines) > 4000:
            lines = lines[-4000:]
        parts.append("## ذاكرتك الطويلة (أشياء تذكرتها عن المستخدم)\n" + lines)
    if summary:
        parts.append("## ملخص المحادثة السابقة\n" + summary)
    return "\n\n".join(parts)


def compress_history(state):
    """إذا طال التاريخ: نلخص القديم ونحتفظ بآخر الرسائل فقط."""
    msgs = state["messages"]
    size = sum(len(m.get("content") or "") + 60 for m in msgs if isinstance(m.get("content"), str))
    if size <= CFG["max_history_chars"]:
        return
    cut = max(0, len(msgs) - 8)
    while cut > 0 and msgs[cut].get("role") != "user":
        cut -= 1
    if cut == 0:
        return
    old = msgs[:cut]
    chunks = []
    if state.get("summary"):
        chunks.append("ملخص سابق: " + state["summary"])
    for m in old:
        role = m.get("role")
        if role == "tool":
            continue
        text = (m.get("content") or "").strip()
        if not text:
            continue
        label = {"user": "المستخدم", "assistant": "المساعد"}.get(role, role)
        chunks.append(f"{label}: {text[:2000]}")
    prompt = ("لخّص المحادثة التالية في نقاط قصيرة تحفظ: هوية المستخدم وتفضيلاته، المواضيع المهمة، "
              "القرارات، وأي معلومة قد يحتاجها لاحقاً. بنفس لغة المحادثة وبلا حشو.\n\n" + "\n".join(chunks))
    try:
        summary, _, _ = call_model([{"role": "user", "content": prompt}],
                                   model=CFG["model_summary"], temperature=0.2, max_tokens=1024)
        if summary.strip():
            state["summary"] = summary.strip()
            state["messages"] = msgs[cut:]
            print(C["dim"] + f"  ↻ تم ضغط التاريخ القديم إلى ملخص ({cut} رسالة)." + C["reset"])
    except Exception as e:
        print(C["red"] + f"  ! تعذّر ضغط التاريخ: {e}" + C["reset"])


# ───────────────────────────── حلقة التفكير والرد ─────────────────────────────

def respond(state, user_text):
    state["messages"].append({"role": "user", "content": user_text})
    compress_history(state)
    rounds = CFG["max_tool_rounds"]

    for i in range(rounds + 2):
        use_tools = TOOLS if i < rounds else None
        messages = [{"role": "system", "content": system_prompt_for(state.get("summary", ""))}] + state["messages"]
        flags = {"think": False, "text": False}

        def on_think(t, flags=flags):
            if not CFG["show_thinking"]:
                return
            if not flags["think"]:
                sys.stdout.write(C["dim"] + "… ")
                flags["think"] = True
            sys.stdout.write(t)
            sys.stdout.flush()

        def on_text(t, flags=flags):
            if not flags["text"]:
                if flags["think"]:
                    sys.stdout.write(C["reset"] + "\n\n")
                sys.stdout.write(C["cyan"] + "◆ " + C["reset"])
                flags["text"] = True
            sys.stdout.write(t)
            sys.stdout.flush()

        try:
            content, reasoning, calls = call_model(messages, tools=use_tools,
                                                   on_text=on_text, on_think=on_think)
        except Exception as e:
            if flags["think"] or flags["text"]:
                sys.stdout.write(C["reset"] + "\n")
            print(C["red"] + "خطأ في الاتصال بالنموذج: " + str(e) + C["reset"])
            state["messages"].append({"role": "assistant", "content": ""})
            return

        if flags["think"] or flags["text"]:
            sys.stdout.write(C["reset"] + "\n")

        if not calls:
            state["messages"].append({"role": "assistant", "content": content})