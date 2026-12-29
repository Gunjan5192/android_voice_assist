import json
import logging
import os
import re
import threading
import time
import uuid
from collections import deque
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Literal, Optional

import httpx
from dotenv import load_dotenv
from fastapi import FastAPI
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")
logger = logging.getLogger("voice_assistant")

BACKEND_DIR = Path(__file__).resolve().parent
load_dotenv(BACKEND_DIR / ".env", override=False)
load_dotenv(BACKEND_DIR.parent / ".env", override=False)

app = FastAPI(title="Android Voice Assistant (Screen-Aware, Action-First)")

PENDING_TTL_SECONDS = 20
SESSION_TTL_SECONDS = 300  # 5-minute sliding-window session memory TTL
MAX_SESSION_TURNS = 5
MAX_AUTONOMOUS_STEPS = 12
AUDIT_LOG_PATH = BACKEND_DIR / "audit.log.jsonl"

RiskLevel = Literal["SAFE", "CONFIRM_REQUIRED", "BLOCKED"]

IntentName = Literal[
    "whatsapp_send",
    "youtube_search",
    "youtube_play",
    "web_search",
    "open_url",
    "dial_contact",
    "call_contact",
    "send_sms",
    "set_alarm",
    "set_timer",
    "open_app",
    "maps_search",
    "maps_navigate",
    "adjust_volume",
    "toggle_flashlight",
    "media_control",
    "open_settings",
    "open_camera",
    "create_calendar_event",
    "CLICK_NODE",
    "TYPE_TEXT",
    "SCROLL",
    "WAIT_AND_RECHECK",
    "blocked",
    "none",
]

# Server-side risk policy (NEVER trust the LLM alone to downgrade risk)
RISK_POLICY: dict[str, RiskLevel] = {
    "youtube_search": "SAFE",
    "youtube_play": "SAFE",
    "web_search": "SAFE",
    "open_url": "SAFE",
    "dial_contact": "SAFE",
    "set_alarm": "SAFE",
    "set_timer": "SAFE",
    "open_app": "SAFE",
    "maps_search": "SAFE",
    "maps_navigate": "SAFE",
    "adjust_volume": "SAFE",
    "toggle_flashlight": "SAFE",
    "media_control": "SAFE",
    "open_settings": "SAFE",
    "open_camera": "SAFE",
    "CLICK_NODE": "SAFE",
    "TYPE_TEXT": "SAFE",
    "SCROLL": "SAFE",
    "WAIT_AND_RECHECK": "SAFE",
    "none": "SAFE",
    "whatsapp_send": "CONFIRM_REQUIRED",
    "send_sms": "CONFIRM_REQUIRED",
    "call_contact": "CONFIRM_REQUIRED",
    "create_calendar_event": "CONFIRM_REQUIRED",
    "blocked": "BLOCKED",
}

CONFIRM_REQUIRED_INTENTS = {k for k, v in RISK_POLICY.items() if v == "CONFIRM_REQUIRED"}
RISK_ORDER: dict[str, int] = {"SAFE": 0, "CONFIRM_REQUIRED": 1, "BLOCKED": 2}

BLOCKED_SETTINGS = {
    "security",
    "lockscreen",
    "biometric",
    "fingerprint",
    "privacy",
    "factory_reset",
    "reset",
    "developer",
    "accessibility",
    "device_admin",
    "passwords",
    "accounts",
}

DESTRUCTIVE_CLICK_PATTERNS = re.compile(
    r"\b(confirm\s*ride|book\s*ride|book\s*now|request\s*uber|confirm\s*uber|pay\s*now|place\s*order|"
    r"checkout|complete\s*payment|send\s*money|transfer|delete|uninstall|remove\s*account|"
    r"send\s*message|^send$|^pay$|^book$)\b",
    re.IGNORECASE,
)

BLOCKED_PATTERNS = re.compile(
    r"\b("
    r"upi|gpay|google\s*pay|phonepe|paytm|bhim|bank(ing)?|transfer\s+money|send\s+money|"
    r"pay\s+\d+|payment|netbanking|neft|imps|rtgs|credit\s*card|debit\s*card|cvv|"
    r"otp|one[\s-]*time\s*password|verification\s*code|2fa|"
    r"password\s*manager|1password|bitwarden|keepass|lastpass|keychain|"
    r"factory\s*reset|wipe\s*(phone|device|data)|erase\s*all|"
    r"uninstall|delete\s+(all\s+)?(files|photos|videos|app|data|messages|contacts)|"
    r"format\s+(storage|sd\s*card|phone)|disable\s+(lock|pin|password|security)"
    r")\b",
    re.IGNORECASE,
)

CANCEL_PATTERNS = re.compile(
    r"^\s*(cancel|stop|never\s*mind|abort|forget\s*it|no\s+thanks|don'?t\s+send|don'?t|nah|no)\s*[.!?]*\s*$",
    re.IGNORECASE,
)

CONFIRM_PATTERNS = re.compile(
    r"^\s*(yes|yep|yeah|yes\s*,?\s*confirm|yes\s*,?\s*send(\s+it)?|send|send\s+it|confirm|go\s+ahead|"
    r"do\s+it|call|place\s+it|create\s+it|okay\s+send|ok\s+send|ok|okay|sure|proceed)\s*[.!?]*\s*$",
    re.IGNORECASE,
)

EDIT_PREFIX_PATTERN = re.compile(
    r"^\s*(?:actually\s*,?\s*)?(?:change|edit|make|update|replace)(?:\s+(?:the\s+)?(?:message|text|it|draft))?\s+(?:to|with)\s+(.+?)\s*[.!?]*$",
    re.IGNORECASE,
)

FOLLOWUP_SAY_PREFIX = re.compile(
    r"^\s*(?:tell\s+(?:him|her|them)|say(?:\s+that)?|write)\s+(.+?)\s*$",
    re.IGNORECASE,
)

# Meta-complaints / corrections should never be swallowed as a WhatsApp draft message body
NON_MESSAGE_FEEDBACK_PATTERN = re.compile(
    r"\b(don'?t\s+repeat|stop\s+talking|be\s+quiet|shut\s+up|too\s+long|repeat\s+the\s+number|read\s+the\s+number)\b",
    re.IGNORECASE,
)

# Ordinal fast-path patterns ("first one", "1st one", "fast one", "pehla", "call 4th", "last")
ORDINAL_WORDS: dict[str, int] = {
    "first": 0, "1st": 0, "one": 0, "1": 0, "fast": 0, "firs": 0, "forst": 0, "won": 0, "pehla": 0, "pahla": 0, "pehle": 0, "ek": 0,
    "second": 1, "2nd": 1, "two": 1, "2": 1, "secnd": 1, "too": 1, "tu": 1, "dusra": 1, "doosra": 1, "dusre": 1, "do": 1,
    "third": 2, "3rd": 2, "three": 2, "3": 2, "thrd": 2, "tree": 2, "tisra": 2, "teesra": 2, "teen": 2,
    "fourth": 3, "4th": 3, "four": 3, "4": 3, "forth": 3, "for": 3, "chautha": 3, "chotha": 3, "chaar": 3, "char": 3,
    "fifth": 4, "5th": 4, "five": 4, "5": 4, "fith": 4, "panchva": 4, "paanchva": 4, "panch": 4, "paanch": 4,
    "sixth": 5, "6th": 5, "six": 5, "6": 5, "chhatha": 5,
    "seventh": 6, "7th": 6, "seven": 6, "7": 6, "saatva": 6,
    "eighth": 7, "8th": 7, "eight": 7, "8": 7, "aathva": 7,
    "ninth": 8, "9th": 8, "nine": 8, "9": 8,
    "tenth": 9, "10th": 9, "ten": 9, "10": 9,
}

ORDINAL_FILLERS = {
    "call", "dial", "ring", "pick", "select", "choose", "message", "text", "send", "to",
    "open", "go", "with", "the", "number", "num", "no", "option", "choice", "contact",
    "person", "one", "wala", "vala", "please", "plz", "bro", "bhai", "okay", "ok",
    "yes", "yeah", "uh", "um", "hey", "is", "it",
}

RE_ORDINAL_SELECT = re.compile(
    r"^\s*(?:(?:call|dial|pick|select|choose|message|text|open)\s+)?(?:the\s+|number\s+|option\s+)?("
    + "|".join(sorted(ORDINAL_WORDS.keys(), key=len, reverse=True))
    + r"|last|aakhri|akhri)(?:\s+one|\s+contact|\s+number|\s+wala|\s+vala)?(?:\s+please)?\s*[.!?]*\s*$",
    re.IGNORECASE,
)

# Fast deterministic command regexes
RE_WA_DRAFT_ONLY = re.compile(
    r"^\s*(?:draft|prepare|compose|start|write|send)\s+(?:a\s+)?(?:whatsapp\s+)?(?:message|msg|text)\s+to\s+([a-zA-Z0-9\s.'-]{1,40}?)\s*(?:on\s+whatsapp)?\s*[.!?]*$",
    re.IGNORECASE,
)
RE_WA_FULL = re.compile(
    r"^\s*(?:send\s+(?:a\s+)?(?:whatsapp\s+)?(?:message|msg|text)\s+to|whatsapp|message|msg)\s+([a-zA-Z0-9\s.'-]{1,40}?)\s+(?:on\s+whatsapp\s+)?(?:saying|that|say|:)\s+(.+?)\s*$",
    re.IGNORECASE,
)
RE_WA_DIRECT_ON_WA = re.compile(
    r"^\s*(?:text|message|send)\s+([a-zA-Z0-9\s.'-]{1,40}?)\s+on\s+whatsapp\s+(.+?)\s*$",
    re.IGNORECASE,
)
RE_SMS_DRAFT_ONLY = re.compile(
    r"^\s*(?:sms|draft\s+an?\s+sms|send\s+an?\s+sms)\s+(?:to\s+)?([a-zA-Z0-9\s.'-]{1,40}?)\s*[.!?]*$",
    re.IGNORECASE,
)
RE_SMS_FULL = re.compile(
    r"^\s*(?:sms|send\s+(?:an?\s+)?(?:sms|text)\s+to|text)\s+([a-zA-Z0-9\s.'-]{1,40}?)\s+(?:saying|that|say|:)\s+(.+?)\s*$",
    re.IGNORECASE,
)
RE_CALL = re.compile(r"^\s*(?:please\s+)?call\s+(.+?)\s*[.!?]*$", re.IGNORECASE)
RE_DIAL = re.compile(r"^\s*(?:please\s+)?dial\s+(.+?)\s*[.!?]*$", re.IGNORECASE)
RE_OPEN_SETTINGS = re.compile(
    r"^\s*(?:open|show|go\s+to)\s+(?:the\s+)?([a-zA-Z_\s-]+?)\s*settings\s*[.!?]*$",
    re.IGNORECASE,
)
RE_OPEN_APP = re.compile(r"^\s*(?:please\s+)?(?:open|launch|start)\s+(.+?)\s*[.!?]*$", re.IGNORECASE)
RE_YT_PLAY = re.compile(r"^\s*play\s+(.+?)\s+on\s+youtube\s*[.!?]*$", re.IGNORECASE)
RE_YT_SEARCH = re.compile(
    r"^\s*(?:search\s+(?:on\s+)?youtube\s+for|youtube\s+search)\s+(.+?)\s*[.!?]*$",
    re.IGNORECASE,
)
RE_WEB_SEARCH = re.compile(
    r"^\s*(?:google|search\s+(?:google|the\s+web|online)\s+for|search\s+for)\s+(.+?)\s*[.!?]*$",
    re.IGNORECASE,
)
RE_MAPS_NAV = re.compile(r"^\s*(?:navigate|directions|take\s+me)\s+to\s+(.+?)\s*[.!?]*$", re.IGNORECASE)
RE_FLASHLIGHT_ON = re.compile(
    r"^\s*(?:please\s+)?(?:(?:open|turn\s+on|switch\s+on|put\s+on|enable|start|activate)\s+(?:the\s+|my\s+)?(?:flashlight|torch|flash|torch\s*light|light)|(?:flashlight|torch|flash|torch\s*light)\s+(?:on|chalu(?:\s+karo)?|start|open))\s*[.!?]*\s*$",
    re.IGNORECASE,
)
RE_FLASHLIGHT_OFF = re.compile(
    r"^\s*(?:please\s+)?(?:(?:close|turn\s+off|switch\s+off|put\s+off|disable|stop|shut\s+off|deactivate)\s+(?:the\s+|my\s+)?(?:flashlight|torch|flash|torch\s*light|light)|(?:flashlight|torch|flash|torch\s*light)\s+(?:off|band(?:\s+karo)?|stop|close))\s*[.!?]*\s*$",
    re.IGNORECASE,
)
RE_VOLUME_SET = re.compile(r"^\s*set\s+(?:the\s+)?volume\s+to\s+(\d{1,3})\s*%?\s*[.!?]*$", re.IGNORECASE)
RE_VOLUME_DIR = re.compile(
    r"^\s*(?:(?:turn\s+)?volume\s+(up|down)|increase\s+volume|decrease\s+volume|(mute|unmute)(?:\s+(?:volume|phone|audio|sound))?)\s*[.!?]*$",
    re.IGNORECASE,
)
RE_MEDIA = re.compile(
    r"^\s*(play|pause|resume|next|previous)\s*(?:music|song|track|audio|video)?\s*[.!?]*$",
    re.IGNORECASE,
)
RE_CAMERA = re.compile(
    r"^\s*(?:open\s+(?:the\s+)?(front|back|rear|selfie)?\s*camera|take\s+a\s+(selfie|photo|picture)|click\s+(?:a\s+)?(?:the\s+)?(photo|picture|selfie))\s*[.!?]*$",
    re.IGNORECASE,
)
RE_TIMER = re.compile(
    r"^\s*(?:set\s+(?:a\s+)?timer\s+for|timer\s+for)\s+(\d+)\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?)\s*[.!?]*$",
    re.IGNORECASE,
)
RE_TIME_VALUE = re.compile(r"^\d{1,2}(?::\d{2})?\s*(?:am|pm)?$", re.IGNORECASE)
RE_TIME_IN_TEXT = re.compile(r"\b(\d{1,2}(?::\d{2})?\s*(?:am|pm)?)\b", re.IGNORECASE)

SETTINGS_ALIAS_MAP = {
    "wi-fi": "wifi",
    "wi fi": "wifi",
    "wifi": "wifi",
    "mobile data": "mobile_data",
    "internet": "mobile_data",
    "data": "mobile_data",
    "bluetooth": "bluetooth",
    "display": "display",
    "brightness": "display",
    "screen": "display",
    "sound": "sound",
    "audio": "sound",
    "volume": "sound",
    "general": "general",
    "": "general",
}

SYSTEM_PROMPT = """You are an ultra-concise, action-first Android voice & screen agent.

STRICT BREVITY & SMART INFERENCE RULES:
- Execute the user's exact command with ZERO filler, greetings, or explanations.
- Always INFER intended apps/actions from speech-recognition typos and natural synonyms:
  - "open shrome" / "open krome" / "open crome" -> open_app {"app_name": "Chrome"}
  - "open torch" / "start flash" / "open light" / "torch chalu karo" -> toggle_flashlight {"enabled": true}
  - "close torch" / "torch band karo" -> toggle_flashlight {"enabled": false}
  - "open watsap" -> open_app {"app_name": "WhatsApp"}
  - "open utube" -> open_app {"app_name": "YouTube"}
  - "call mohit yadav by 24" -> call_contact {"contact_name": "Mohit Yadav Y24"}
- Set `tts_reply` to "" (empty) or at most 2-3 words (e.g., "Opening Chrome", "Calling Mom", "Searching Airport").
- NEVER read out phone numbers or digits aloud.
- Set `silent_handoff` to true when launching an app, typing, clicking, or scrolling without needing a spoken reply.

INTENTS:
Standard intents:
- "whatsapp_send" [CONFIRM_REQUIRED]: params={"contact_name", "phone_number"?, "message"}
- "send_sms" [CONFIRM_REQUIRED]: params={"contact_name", "phone_number"?, "message"}
- "call_contact" [CONFIRM_REQUIRED]: params={"contact_name", "phone_number"?}
- "dial_contact" [SAFE]: params={"contact_name", "phone_number"?}
- "open_app" [SAFE]: params={"app_name"}
- "youtube_play" / "youtube_search" / "web_search" [SAFE]: params={"query"}
- "open_url" [SAFE]: params={"url"}
- "set_alarm" [SAFE]: params={"hour", "minute", "label"}
- "set_timer" [SAFE]: params={"seconds", "label"}
- "maps_search" [SAFE]: params={"query"}
- "maps_navigate" [SAFE]: params={"destination"}
- "adjust_volume" [SAFE]: params={"direction": "up"|"down"|"mute"|"unmute"|"set", "level"?, "stream"?}
- "toggle_flashlight" [SAFE]: params={"enabled": true|false}
- "media_control" [SAFE]: params={"command": "play"|"pause"|"next"|"previous"|"toggle"}
- "open_settings" [SAFE]: params={"setting": "wifi"|"mobile_data"|"bluetooth"|"display"|"sound"|"general"}
- "open_camera" [SAFE]: params={"lens": "back"|"front"}
- "create_calendar_event" [CONFIRM_REQUIRED]: params={"title", "start_time_iso"?, "duration_minutes"?, "location"?}
- "blocked" [BLOCKED]: Payments, UPI, OTPs, passwords, uninstalls, deletions, security/reset settings.
- "none" [SAFE]: Only when no action applies.

DYNAMIC SCREEN AUTOMATION INTENTS (use when `screen_context` is provided and the user wants to interact with the current app):
- "CLICK_NODE" [SAFE unless button is Confirm Ride/Pay/Book/Send/Delete -> then CONFIRM_REQUIRED]:
  params={"nodeId": int?, "text": str?, "contentDesc": str?, "wait_after_ms": int?}
- "TYPE_TEXT" [SAFE]:
  params={"nodeId": int?, "text": str, "target_hint": str?, "wait_after_ms": int?}
- "SCROLL" [SAFE]:
  params={"direction": "UP"|"DOWN"}
- "WAIT_AND_RECHECK" [SAFE]:
  params={"delay_ms": 900, "reason": str?}

You may also return a `steps` array (1-3 steps) for immediate sequential actions (e.g., CLICK_NODE "Where to?", then WAIT_AND_RECHECK, or TYPE_TEXT then WAIT_AND_RECHECK).
For example, on Uber home screen (`com.ubercab`), if user says "Search airport":
- If only "Where to?" is visible (no editable box): return `intent: "CLICK_NODE"`, `params: {"nodeId": <id>, "text": "Where to?", "wait_after_ms": 900}`, and include a second step `{"intent": "WAIT_AND_RECHECK", "params": {"delay_ms": 900}}`!
- If an editable destination box is visible and empty: return `intent: "TYPE_TEXT"`, `params: {"nodeId": <editable_id>, "text": "Airport", "wait_after_ms": 1000}` with step `WAIT_AND_RECHECK`.
- If autocomplete results containing "Airport" are visible: return `intent: "CLICK_NODE"` on the best matching Airport row.

RETURN STRICT JSON ONLY matching this exact schema:
{
  "action_id": null,
  "intent": "CLICK_NODE",
  "params": {"nodeId": 3, "text": "Where to?", "wait_after_ms": 900},
  "steps": [{"intent": "CLICK_NODE", "params": {"nodeId": 3, "text": "Where to?"}}, {"intent": "WAIT_AND_RECHECK", "params": {"delay_ms": 900}}],
  "risk_level": "SAFE",
  "requires_confirmation": false,
  "missing_slots": [],
  "tts_reply": "Searching Airport",
  "silent_handoff": false,
  "continue_autonomous": false
}

LONG MULTI-STEP TASKS:
- If the user asks for a multi-step goal spanning app launch + in-app interaction (e.g., "Open Uber and search airport", "Open YouTube and search lo-fi", "Open WhatsApp and open Mom's chat"), return Step 1 (`open_app`), include `{"intent": "WAIT_AND_RECHECK", "params": {"delay_ms": 1500}}` in `steps`, and set `"continue_autonomous": true` so the client captures the newly opened app screen and sends it back for the next step.
- Set `"continue_autonomous": false` once the user's goal is fully satisfied (or when waiting for confirmation)."""


def _get_llm_config() -> dict[str, Any]:
    """Selects active LLM provider from env: Gemini preferred if GEMINI_API_KEY is set."""
    preferred = (os.getenv("LLM_PROVIDER") or "").strip().lower()
    gemini_key = (os.getenv("GEMINI_API_KEY") or "").strip()
    adaption_key = (os.getenv("ADAPTION_API_KEY") or "").strip()

    if (preferred == "gemini" and gemini_key) or (gemini_key and preferred != "adaption"):
        return {
            "provider": "gemini",
            "api_key": gemini_key,
            "model": (os.getenv("GEMINI_MODEL") or "gemini-2.5-flash").strip(),
            "base_url": (os.getenv("GEMINI_BASE_URL") or "https://generativelanguage.googleapis.com/v1beta").strip().rstrip("/"),
            "api_key_loaded": True,
        }
    if adaption_key:
        return {
            "provider": "adaption",
            "api_key": adaption_key,
            "model": (os.getenv("ADAPTION_MODEL") or "glm-5.3-flash").strip(),
            "base_url": (os.getenv("ADAPTION_BASE_URL") or "https://api.prod.adaptionlabs.ai/api/v1").strip().rstrip("/"),
            "api_key_loaded": True,
        }
    return {
        "provider": "none",
        "api_key": "",
        "model": (os.getenv("GEMINI_MODEL") or os.getenv("ADAPTION_MODEL") or "gemini-2.5-flash").strip(),
        "base_url": "",
        "api_key_loaded": False,
    }


_http_client = httpx.Client(
    timeout=httpx.Timeout(connect=5.0, read=18.0, write=10.0, pool=5.0),
    limits=httpx.Limits(max_keepalive_connections=6, max_connections=12),
)
_state_lock = threading.RLock()
_audit_lock = threading.RLock()
_pending_actions: dict[str, dict[str, Any]] = {}


def _invoke_llm(system_prompt: str, user_message: str) -> str:
    """Calls Gemini REST API (strict JSON mode) or Adaption OpenAI-compatible API via keep-alive httpx."""
    cfg = _get_llm_config()
    if not cfg["api_key_loaded"]:
        raise RuntimeError(
            "No LLM API key loaded. Set GEMINI_API_KEY (or ADAPTION_API_KEY) in "
            "android-voice-assistant/backend/.env or android-voice-assistant/.env."
        )

    provider = cfg["provider"]
    model = cfg["model"]
    base_url = cfg["base_url"]
    api_key = cfg["api_key"]

    if provider == "gemini":
        url = f"{base_url}/models/{model}:generateContent"
        payload = {
            "systemInstruction": {"parts": [{"text": system_prompt}]},
            "contents": [{"role": "user", "parts": [{"text": user_message}]}],
            "generationConfig": {
                "temperature": 0,
                "responseMimeType": "application/json",
            },
        }
        resp = _http_client.post(url, params={"key": api_key}, json=payload)
        if resp.status_code >= 400:
            body_preview = resp.text[:400]
            logger.error("Gemini HTTP %s (model=%s): %s", resp.status_code, model, body_preview)
            raise RuntimeError(f"Gemini HTTP {resp.status_code} (model={model}): {body_preview}")
        data = resp.json()
        candidates = data.get("candidates") or []
        if not candidates:
            feedback = data.get("promptFeedback")
            logger.error("Gemini returned no candidates: %s", json.dumps(feedback)[:300])
            raise RuntimeError(f"Gemini returned no candidates: {feedback}")
        parts = (candidates[0].get("content") or {}).get("parts") or []
        text = "".join(p.get("text", "") for p in parts if isinstance(p, dict)).strip()
        if not text:
            raise RuntimeError(f"Gemini returned empty text (finishReason={candidates[0].get('finishReason')})")
        return text

    # Adaption / OpenAI-compatible endpoint
    url = f"{base_url}/chat/completions"
    headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
    payload: dict[str, Any] = {
        "model": model,
        "temperature": 0,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_message},
        ],
    }
    resp = _http_client.post(url, headers=headers, json=payload)
    # Fallback once without response_format if the provider rejects strict JSON mode parameter
    if resp.status_code == 400 and "response_format" in resp.text.lower():
        logger.warning("Provider rejected response_format=json_object; retrying without it.")
        payload.pop("response_format", None)
        resp = _http_client.post(url, headers=headers, json=payload)
    if resp.status_code >= 400:
        body_preview = resp.text[:400]
        logger.error("Adaption LLM HTTP %s (model=%s): %s", resp.status_code, model, body_preview)
        raise RuntimeError(f"LLM HTTP {resp.status_code} (model={model}): {body_preview}")
    data = resp.json()
    choices = data.get("choices") or []
    if not choices:
        raise RuntimeError(f"LLM returned no choices: {str(data)[:300]}")
    content = (choices[0].get("message") or {}).get("content") or ""
    if not isinstance(content, str) or not content.strip():
        raise RuntimeError("LLM returned empty content.")
    return content.strip()


def _normalize_ts(ts: Optional[float]) -> Optional[float]:
    if ts is None:
        return None
    if ts > 10_000_000_000:
        return ts / 1000.0
    return ts


class ContactChoice(BaseModel):
    display_name: str
    phone_number: str
    e164_number: Optional[str] = None


class ClientContext(BaseModel):
    last_intent: Optional[str] = None
    last_recipient: Optional[str] = None
    last_phone: Optional[str] = None
    last_draft_message: Optional[str] = None
    last_app: Optional[str] = None
    pending_choices: list[ContactChoice] = Field(default_factory=list)
    pending_choice_intent: Optional[str] = None
    timestamp: Optional[float] = None


class ScreenNode(BaseModel):
    nodeId: int
    text: str = ""
    contentDesc: str = ""
    viewId: str = ""
    className: str = ""
    clickable: bool = False
    editable: bool = False
    scrollable: bool = False


class ScreenContext(BaseModel):
    packageName: str = ""
    nodes: list[ScreenNode] = Field(default_factory=list)


class ActionStep(BaseModel):
    intent: IntentName
    params: dict[str, Any] = Field(default_factory=dict)


class CommandRequest(BaseModel):
    text: str = Field(min_length=1, max_length=1000)
    hypotheses: list[str] = Field(default_factory=list)
    session_id: Optional[str] = None
    device_id: Optional[str] = None
    pending_action_id: Optional[str] = None
    pending_draft: Optional[dict[str, Any]] = None
    pending_choices: list[ContactChoice] = Field(default_factory=list)
    pending_choice_intent: Optional[str] = None
    client_context: Optional[ClientContext] = None
    screen_context: Optional[ScreenContext] = None
    step_count: int = 0


class ActionResponse(BaseModel):
    action_id: Optional[str] = None
    intent: IntentName
    params: dict[str, Any] = Field(default_factory=dict)
    steps: list[ActionStep] = Field(default_factory=list)
    risk_level: RiskLevel
    requires_confirmation: bool
    missing_slots: list[str] = Field(default_factory=list)
    pending_choices: list[ContactChoice] = Field(default_factory=list)
    tts_reply: str = Field(default="", description="Empty or 2-3 word action-first confirmation; never read phone numbers")
    silent_handoff: bool = False
    continue_autonomous: bool = False
    matched_by: str = "llm"
    latency_ms: float = 0.0
    session_expired: bool = False
    active_task: Optional[dict[str, Any]] = None
    error: Optional[str] = None


class ConfirmRequest(BaseModel):
    action_id: str
    decision: Literal["approve", "cancel", "edit"]
    correction: Optional[str] = None


class ConfirmResponse(BaseModel):
    action_id: str
    status: Literal["approved", "cancelled", "expired", "not_found", "edit"]
    intent: Optional[str] = None
    params: dict[str, Any] = Field(default_factory=dict)
    risk_level: Optional[RiskLevel] = None
    tts_reply: str


class SessionStore:
    """Thread-safe sliding-window session memory (last 5 turns + active_task + pending_choices) with 5-min TTL."""

    def __init__(self, ttl_seconds: int = SESSION_TTL_SECONDS, max_turns: int = MAX_SESSION_TURNS):
        self.ttl_seconds = ttl_seconds
        self.max_turns = max_turns
        self._sessions: dict[str, dict[str, Any]] = {}
        self._lock = threading.Lock()

    def _purge_locked(self, now: float) -> None:
        expired = [sid for sid, data in self._sessions.items() if now - data["updated_at"] > self.ttl_seconds]
        for sid in expired:
            self._sessions.pop(sid, None)

    def active_count(self, now: Optional[float] = None) -> int:
        ts = now if now is not None else time.time()
        with self._lock:
            self._purge_locked(ts)
            return len(self._sessions)

    def get_or_hydrate(
        self,
        session_id: Optional[str],
        client_context: Optional[ClientContext] = None,
        now: Optional[float] = None,
    ) -> tuple[Optional[dict[str, Any]], bool]:
        if not session_id:
            return (None, False)
        ts = now if now is not None else time.time()
        with self._lock:
            existing = self._sessions.get(session_id)
            if existing is not None:
                if ts - existing["updated_at"] > self.ttl_seconds:
                    self._sessions.pop(session_id, None)
                    return (None, True)
                task = existing.get("active_task")
                return (dict(task) if isinstance(task, dict) else None, False)

            if client_context is not None and (client_context.last_intent or client_context.pending_choices):
                ctx_ts = _normalize_ts(client_context.timestamp)
                if ctx_ts is not None and (ts - ctx_ts) > self.ttl_seconds:
                    return (None, True)
                hydrated_task = {
                    "last_intent": client_context.last_intent,
                    "last_recipient": client_context.last_recipient,
                    "last_phone": client_context.last_phone,
                    "last_draft_message": client_context.last_draft_message,
                    "last_app": client_context.last_app,
                    "pending_choices": [c.model_dump() for c in client_context.pending_choices],
                    "pending_choice_intent": client_context.pending_choice_intent,
                    "timestamp": ctx_ts if ctx_ts is not None else ts,
                }
                self._sessions[session_id] = {
                    "turns": deque(maxlen=self.max_turns),
                    "active_task": hydrated_task,
                    "updated_at": ts,
                }
                return (dict(hydrated_task), False)

            return (None, False)

    def get_turns(self, session_id: Optional[str], now: Optional[float] = None) -> list[dict[str, Any]]:
        if not session_id:
            return []
        ts = now if now is not None else time.time()
        with self._lock:
            self._purge_locked(ts)
            sess = self._sessions.get(session_id)
            return list(sess["turns"]) if sess else []

    def record_turn(
        self,
        session_id: Optional[str],
        user_text: str,
        intent: str,
        params: dict[str, Any],
        pending_choices: Optional[list[ContactChoice]] = None,
        clear_task: bool = False,
        now: Optional[float] = None,
    ) -> Optional[dict[str, Any]]:
        if not session_id:
            return None
        ts = now if now is not None else time.time()
        with self._lock:
            self._purge_locked(ts)
            sess = self._sessions.get(session_id)
            if sess is None:
                sess = {"turns": deque(maxlen=self.max_turns), "active_task": None, "updated_at": ts}
                self._sessions[session_id] = sess

            sess["turns"].append({"role": "user", "text": user_text[:300], "intent": intent, "timestamp": ts})
            if len(sess["turns"]) > self.max_turns:
                sess["turns"] = deque(list(sess["turns"])[-self.max_turns :], maxlen=self.max_turns)

            if clear_task:
                sess["active_task"] = None
            elif pending_choices:
                sess["active_task"] = {
                    "last_intent": intent,
                    "pending_choices": [c.model_dump() for c in pending_choices],
                    "pending_choice_intent": intent,
                    "timestamp": ts,
                }
            elif intent not in ("none", "blocked", "WAIT_AND_RECHECK"):
                prev = sess.get("active_task") or {}
                recipient = _str_slot(params, "contact_name") or (
                    prev.get("last_recipient") if prev.get("last_intent") == intent else None
                )
                phone = _str_slot(params, "phone_number") or (
                    prev.get("last_phone") if prev.get("last_intent") == intent else None
                )
                draft_msg = _str_slot(params, "message") or None
                app_name = _str_slot(params, "app_name") or (
                    prev.get("last_app") if prev.get("last_intent") == intent else None
                )
                sess["active_task"] = {
                    "last_intent": intent,
                    "last_recipient": recipient or None,
                    "last_phone": phone or None,
                    "last_draft_message": draft_msg,
                    "last_app": app_name or None,
                    "pending_choices": [],
                    "pending_choice_intent": None,
                    "timestamp": ts,
                }
            sess["updated_at"] = ts
            task = sess.get("active_task")
            return dict(task) if isinstance(task, dict) else None

    def clear_task(self, session_id: Optional[str]) -> None:
        if not session_id:
            return
        with self._lock:
            sess = self._sessions.get(session_id)
            if sess:
                sess["active_task"] = None


_session_store = SessionStore()


def write_audit(
    action_id: Optional[str],
    intent: str,
    risk_level: str,
    status: str,
    detail: str = "",
    session_id: Optional[str] = None,
    device_id: Optional[str] = None,
) -> None:
    entry: dict[str, Any] = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "action_id": action_id,
        "intent": intent,
        "risk_level": risk_level,
        "status": status,
        "detail": detail[:220],
    }
    if session_id:
        entry["session_id"] = session_id[:64]
    if device_id:
        entry["device_id"] = device_id[:64]
    try:
        with _audit_lock:
            with AUDIT_LOG_PATH.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps(entry) + "\n")
    except Exception:
        pass


def _purge_expired_locked(now: float) -> None:
    expired = [aid for aid, rec in _pending_actions.items() if rec["expires_at"] <= now]
    for aid in expired:
        rec = _pending_actions.pop(aid)
        write_audit(aid, rec["intent"], rec["risk_level"], "expired", "20s TTL exceeded")


def store_pending_action(
    intent: str,
    params: dict[str, Any],
    risk_level: RiskLevel,
    session_id: Optional[str] = None,
) -> str:
    action_id = str(uuid.uuid4())
    now = time.time()
    with _state_lock:
        _purge_expired_locked(now)
        _pending_actions[action_id] = {
            "action_id": action_id,
            "intent": intent,
            "params": params,
            "risk_level": risk_level,
            "session_id": session_id,
            "expires_at": now + PENDING_TTL_SECONDS,
            "used": False,
        }
    return action_id


def extract_json(raw_text: str) -> dict[str, Any]:
    cleaned = re.sub(r"<think>.*?</think>", "", raw_text, flags=re.DOTALL).strip()
    cleaned = re.sub(r"^```(?:json)?\s*|\s*```$", "", cleaned, flags=re.DOTALL).strip()
    match = re.search(r"\{.*\}", cleaned, re.DOTALL)
    if not match:
        raise ValueError(f"No JSON object found in model output: {cleaned[:200]}")
    return json.loads(match.group(0))


def _str_slot(params: dict[str, Any], key: str) -> str:
    val = params.get(key)
    return str(val).strip() if val is not None else ""


def _apply_smart_edit(old_message: str, edit_value: str) -> str:
    clean_val = edit_value.strip().strip("'\"")
    if old_message and RE_TIME_VALUE.match(clean_val) and RE_TIME_IN_TEXT.search(old_message):
        return RE_TIME_IN_TEXT.sub(clean_val, old_message, count=1)
    return clean_val


def _clean_recipient(raw: str) -> str:
    name = raw.strip().strip(".,!?")
    name = re.sub(r"\s+on\s+whatsapp$", "", name, flags=re.IGNORECASE).strip()
    return name


def parse_ordinal_index(text: str, total: int) -> Optional[int]:
    if total <= 0:
        return None
    tokens = re.sub(r"[^a-z0-9\s]", " ", text.lower().replace("#", " ")).split()
    if not tokens:
        return None
    core = [t for t in tokens if t not in ORDINAL_FILLERS]
    if len(core) == 1:
        tok = core[0]
        if tok in ("last", "aakhri", "akhri"):
            return total - 1
        idx = ORDINAL_WORDS.get(tok)
        if idx is not None and 0 <= idx < total:
            return idx
    if not core and "one" in tokens:
        return 0
    if len(tokens) <= 4:
        for tok in tokens:
            if tok in ("last", "aakhri", "akhri"):
                return total - 1
            if tok not in ("one", "to", "for"):
                idx = ORDINAL_WORDS.get(tok)
                if idx is not None and 0 <= idx < total:
                    return idx
    return None


def _short_reply(intent: str, params: dict[str, Any], missing: list[str]) -> tuple[str, bool]:
    """Action-first ultra-short TTS reply (never reads phone numbers aloud)."""
    if missing:
        slot = missing[0]
        if intent == "whatsapp_send":
            return ("Who?" if slot == "contact_name" else "What message?", False)
        if intent == "send_sms":
            return ("Who?" if slot == "contact_name" else "What message?", False)
        if intent in ("call_contact", "dial_contact"):
            return ("Who?", False)
        if intent == "create_calendar_event":
            return ("Event title?", False)
        return (f"Which {slot.replace('_', ' ')}?", False)

    who = _str_slot(params, "contact_name") or "contact"
    if intent == "whatsapp_send":
        return (f"Send to {who}?", False)
    if intent == "send_sms":
        return (f"Text {who}?", False)
    if intent == "call_contact":
        return (f"Calling {who}?", False)
    if intent == "dial_contact":
        return (f"Dialing {who}", True)
    if intent == "open_app":
        return (f"Opening {_str_slot(params, 'app_name')}", True)
    if intent == "toggle_flashlight":
        return ("Flashlight on" if params.get("enabled") else "Flashlight off", True)
    if intent == "adjust_volume":
        direction = _str_slot(params, "direction")
        return (f"Volume {params.get('level')}%" if direction == "set" else f"Volume {direction}", True)
    if intent == "media_control":
        return ("", True)
    if intent == "open_settings":
        return (f"Opening {_str_slot(params, 'setting').replace('_', ' ')}", True)
    if intent == "open_camera":
        return ("", True)
    if intent in ("CLICK_NODE", "TYPE_TEXT", "SCROLL", "WAIT_AND_RECHECK"):
        return ("", True)
    if intent == "youtube_play":
        return (f"Playing {_str_slot(params, 'query')[:24]}", True)
    if intent == "youtube_search":
        return ("Searching YouTube", True)
    if intent == "web_search":
        return ("Searching", True)
    if intent == "maps_navigate":
        return (f"Navigating {_str_slot(params, 'destination')[:20]}", True)
    if intent == "set_timer":
        return ("Timer set", True)
    if intent == "create_calendar_event":
        return ("Save event?", False)
    return ("", True)


def _is_destructive_node_click(params: dict[str, Any], screen_context: Optional[ScreenContext]) -> bool:
    label_parts = [_str_slot(params, "text"), _str_slot(params, "contentDesc")]
    node_id = params.get("nodeId")
    if screen_context and isinstance(node_id, int):
        for n in screen_context.nodes:
            if n.nodeId == node_id:
                label_parts.extend([n.text, n.contentDesc, n.viewId])
                break
    combined = " ".join(p for p in label_parts if p).strip()
    return bool(combined and DESTRUCTIVE_CLICK_PATTERNS.search(combined))


def try_fast_parse(
    text: str,
    active_task: Optional[dict[str, Any]] = None,
    pending_draft: Optional[dict[str, Any]] = None,
    screen_context: Optional[ScreenContext] = None,
) -> Optional[tuple[str, dict[str, Any]]]:
    cleaned = text.strip()
    if not cleaned:
        return None

    # Ignore meta-complaints about talking/numbers instead of swallowing them as draft messages
    if NON_MESSAGE_FEEDBACK_PATTERN.search(cleaned):
        return ("none", {})

    draft_intent: Optional[str] = None
    draft_params: dict[str, Any] = {}
    if isinstance(pending_draft, dict) and pending_draft.get("intent") in ("whatsapp_send", "send_sms"):
        draft_intent = str(pending_draft["intent"])
        if isinstance(pending_draft.get("params"), dict):
            draft_params = dict(pending_draft["params"])
    elif active_task and active_task.get("last_intent") in ("whatsapp_send", "send_sms"):
        draft_intent = str(active_task["last_intent"])
        if active_task.get("last_recipient"):
            draft_params["contact_name"] = active_task["last_recipient"]
        if active_task.get("last_phone"):
            draft_params["phone_number"] = active_task["last_phone"]
        if active_task.get("last_draft_message"):
            draft_params["message"] = active_task["last_draft_message"]

    # 1. Edit existing draft ("Change it to 8:30")
    m_edit = EDIT_PREFIX_PATTERN.match(cleaned)
    if m_edit and draft_intent:
        old_msg = _str_slot(draft_params, "message")
        draft_params["message"] = _apply_smart_edit(old_msg, m_edit.group(1).strip())
        return (draft_intent, draft_params)

    # 2. Full WhatsApp / SMS
    m_wa_full = RE_WA_FULL.match(cleaned)
    if m_wa_full:
        recipient = _clean_recipient(m_wa_full.group(1))
        msg = m_wa_full.group(2).strip().strip("'\"")
        if recipient and msg:
            return ("whatsapp_send", {"contact_name": recipient, "message": msg})

    m_wa_on = RE_WA_DIRECT_ON_WA.match(cleaned)
    if m_wa_on:
        recipient = _clean_recipient(m_wa_on.group(1))
        msg = m_wa_on.group(2).strip().strip("'\"")
        if recipient and msg:
            return ("whatsapp_send", {"contact_name": recipient, "message": msg})

    m_wa_draft = RE_WA_DRAFT_ONLY.match(cleaned)
    if m_wa_draft:
        recipient = _clean_recipient(m_wa_draft.group(1))
        if recipient:
            return ("whatsapp_send", {"contact_name": recipient})

    m_sms_full = RE_SMS_FULL.match(cleaned)
    if m_sms_full:
        recipient = _clean_recipient(m_sms_full.group(1))
        msg = m_sms_full.group(2).strip().strip("'\"")
        if recipient and msg:
            return ("send_sms", {"contact_name": recipient, "message": msg})

    m_sms_draft = RE_SMS_DRAFT_ONLY.match(cleaned)
    if m_sms_draft:
        recipient = _clean_recipient(m_sms_draft.group(1))
        if recipient:
            return ("send_sms", {"contact_name": recipient})

    # 3. Follow-up message body for active draft ("Tell her I'll be home at 8")
    if draft_intent and (_str_slot(draft_params, "contact_name") or _str_slot(draft_params, "phone_number")):
        m_say = FOLLOWUP_SAY_PREFIX.match(cleaned)
        if m_say:
            msg = m_say.group(1).strip().strip("'\"")
            if msg:
                draft_params["message"] = msg
                return (draft_intent, draft_params)
        # Only swallow bare free-form text if the previous turn explicitly had NO draft message yet
        # AND there is no active screen-control intent
        if not _str_slot(draft_params, "message") and not (screen_context and screen_context.nodes):
            if not (
                RE_CALL.match(cleaned)
                or RE_DIAL.match(cleaned)
                or RE_OPEN_APP.match(cleaned)
                or RE_OPEN_SETTINGS.match(cleaned)
                or RE_YT_PLAY.match(cleaned)
                or RE_YT_SEARCH.match(cleaned)
                or RE_WEB_SEARCH.match(cleaned)
                or RE_MAPS_NAV.match(cleaned)
                or RE_FLASHLIGHT_ON.match(cleaned)
                or RE_FLASHLIGHT_OFF.match(cleaned)
                or RE_VOLUME_SET.match(cleaned)
                or RE_VOLUME_DIR.match(cleaned)
                or RE_MEDIA.match(cleaned)
                or RE_CAMERA.match(cleaned)
                or RE_TIMER.match(cleaned)
            ):
                draft_params["message"] = cleaned.strip("'\"")
                return (draft_intent, draft_params)

    # Skip single-action fast-path for compound multi-step tasks ("Open Uber and search airport")
    is_compound_task = bool(re.search(r"\b(?:and|then)\b|,", cleaned, re.IGNORECASE))

    # 4. Calls / Dial
    if not is_compound_task:
        m_call = RE_CALL.match(cleaned)
        if m_call:
            target = m_call.group(1).strip()
            if target and len(target) <= 40:
                digits = re.sub(r"[^0-9+]", "", target)
                if len(digits) >= 7 and not re.search(r"[a-zA-Z]", target):
                    return ("call_contact", {"phone_number": digits})
                return ("call_contact", {"contact_name": target})

        m_dial = RE_DIAL.match(cleaned)
        if m_dial:
            target = m_dial.group(1).strip()
            if target and len(target) <= 40:
                digits = re.sub(r"[^0-9+]", "", target)
                if len(digits) >= 7 and not re.search(r"[a-zA-Z]", target):
                    return ("dial_contact", {"phone_number": digits})
                return ("dial_contact", {"contact_name": target})

    # 5. Settings / Camera / Flashlight / Volume / Media / Timer
    m_settings = RE_OPEN_SETTINGS.match(cleaned)
    if m_settings:
        raw_setting = m_settings.group(1).strip().lower()
        if raw_setting in BLOCKED_SETTINGS or raw_setting.replace(" ", "_") in BLOCKED_SETTINGS:
            return ("blocked", {"setting": raw_setting})
        mapped = SETTINGS_ALIAS_MAP.get(raw_setting)
        if mapped:
            return ("open_settings", {"setting": mapped})

    m_cam = RE_CAMERA.match(cleaned)
    if m_cam:
        lens_raw = (m_cam.group(1) or m_cam.group(2) or m_cam.group(3) or "back").lower()
        lens = "front" if lens_raw in ("front", "selfie") else "back"
        return ("open_camera", {"lens": lens})

    if RE_FLASHLIGHT_ON.match(cleaned):
        return ("toggle_flashlight", {"enabled": True})
    if RE_FLASHLIGHT_OFF.match(cleaned):
        return ("toggle_flashlight", {"enabled": False})

    m_vol_set = RE_VOLUME_SET.match(cleaned)
    if m_vol_set:
        return ("adjust_volume", {"direction": "set", "level": max(0, min(100, int(m_vol_set.group(1)))), "stream": "media"})

    m_vol_dir = RE_VOLUME_DIR.match(cleaned)
    if m_vol_dir:
        lower = cleaned.lower()
        direction = "unmute" if "unmute" in lower else "mute" if "mute" in lower else "down" if ("down" in lower or "decrease" in lower) else "up"
        return ("adjust_volume", {"direction": direction, "stream": "media"})

    m_media = RE_MEDIA.match(cleaned)
    if m_media:
        cmd = m_media.group(1).lower()
        return ("media_control", {"command": "play" if cmd == "resume" else cmd})

    m_timer = RE_TIMER.match(cleaned)
    if m_timer:
        amount = int(m_timer.group(1))
        unit = m_timer.group(2).lower()
        secs = amount * (3600 if unit.startswith("h") else 60 if unit.startswith("m") else 1)
        if secs > 0:
            return ("set_timer", {"seconds": secs, "label": "Timer"})

    # 6. YouTube / Maps / Web / Open app
    m_yt_play = RE_YT_PLAY.match(cleaned)
    if m_yt_play:
        return ("youtube_play", {"query": m_yt_play.group(1).strip()})

    m_yt_search = RE_YT_SEARCH.match(cleaned)
    if m_yt_search:
        return ("youtube_search", {"query": m_yt_search.group(1).strip()})

    m_maps = RE_MAPS_NAV.match(cleaned)
    if m_maps:
        return ("maps_navigate", {"destination": m_maps.group(1).strip()})

    m_web = RE_WEB_SEARCH.match(cleaned)
    if m_web:
        return ("web_search", {"query": m_web.group(1).strip()})

    if not is_compound_task:
        m_app = RE_OPEN_APP.match(cleaned)
        if m_app:
            app_name = m_app.group(1).strip()
            if app_name.lower() == "settings":
                return ("open_settings", {"setting": "general"})
            if app_name and len(app_name) <= 40:
                return ("open_app", {"app_name": app_name})

    return None


def validate_missing_slots(intent: str, params: dict[str, Any]) -> list[str]:
    missing: list[str] = []
    if intent in ("whatsapp_send", "send_sms"):
        if not _str_slot(params, "contact_name") and not _str_slot(params, "phone_number"):
            missing.append("contact_name")
        if not _str_slot(params, "message"):
            missing.append("message")
    elif intent in ("call_contact", "dial_contact"):
        if not _str_slot(params, "contact_name") and not _str_slot(params, "phone_number"):
            missing.append("contact_name")
    elif intent == "open_app":
        if not _str_slot(params, "app_name"):
            missing.append("app_name")
    elif intent in ("youtube_search", "youtube_play", "web_search", "maps_search"):
        if not _str_slot(params, "query"):
            missing.append("query")
    elif intent == "maps_navigate":
        if not _str_slot(params, "destination") and not _str_slot(params, "query"):
            missing.append("destination")
    elif intent == "open_url":
        if not _str_slot(params, "url"):
            missing.append("url")
    elif intent == "set_timer":
        secs = params.get("seconds")
        if not isinstance(secs, (int, float)) or secs <= 0:
            missing.append("seconds")
    elif intent == "create_calendar_event":
        if not _str_slot(params, "title"):
            missing.append("title")
    elif intent == "TYPE_TEXT":
        if not _str_slot(params, "text"):
            missing.append("text")
    elif intent == "SCROLL":
        if _str_slot(params, "direction").upper() not in ("UP", "DOWN"):
            params["direction"] = "DOWN"
    return missing


def strictest_risk(server_risk: RiskLevel, llm_risk: Optional[str]) -> RiskLevel:
    if llm_risk not in RISK_ORDER:
        return server_risk
    return server_risk if RISK_ORDER[server_risk] >= RISK_ORDER[llm_risk] else llm_risk  # type: ignore[return-value]


@app.get("/health")
def health():
    cfg = _get_llm_config()
    return {
        "status": "ok",
        "provider": cfg["provider"],
        "api_key_loaded": cfg["api_key_loaded"],
        "model": cfg["model"],
        "pending_ttl_seconds": PENDING_TTL_SECONDS,
        "session_ttl_seconds": SESSION_TTL_SECONDS,
        "active_sessions": _session_store.active_count(),
        "timestamp": datetime.now(timezone.utc).isoformat(),
    }


@app.get("/audit")
def get_audit(limit: int = 50):
    limit = max(1, min(limit, 200))
    if not AUDIT_LOG_PATH.exists():
        return {"entries": []}
    lines = AUDIT_LOG_PATH.read_text(encoding="utf-8").splitlines()
    entries = []
    for line in lines[-limit:]:
        try:
            entries.append(json.loads(line))
        except Exception:
            continue
    return {"entries": list(reversed(entries))}


def _finalize_response(
    *,
    started: float,
    intent: str,
    params: dict[str, Any],
    llm_risk: Optional[str],
    llm_reply: str,
    llm_silent: Optional[bool],
    steps: Optional[list[ActionStep]],
    matched_by: str,
    req: CommandRequest,
    session_expired: bool,
    llm_missing: Optional[list[str]] = None,
    continue_autonomous: bool = False,
) -> ActionResponse:
    if intent == "open_settings":
        setting_name = _str_slot(params, "setting").lower()
        if setting_name in BLOCKED_SETTINGS:
            write_audit(None, "blocked", "BLOCKED", "blocked", f"open_settings:{setting_name}", req.session_id, req.device_id)
            return ActionResponse(
                action_id=None,
                intent="blocked",
                params={"setting": setting_name},
                risk_level="BLOCKED",
                requires_confirmation=False,
                tts_reply="Blocked",
                matched_by="safety_guard",
                latency_ms=round((time.perf_counter() - started) * 1000, 2),
                session_expired=session_expired,
            )

    policy_risk = RISK_POLICY.get(intent, "SAFE")
    # Gate destructive/financial UI clicks ("Confirm Ride", "Pay", "Book", "Send", "Delete")
    if intent == "CLICK_NODE" and _is_destructive_node_click(params, req.screen_context):
        policy_risk = "CONFIRM_REQUIRED"

    risk_level: RiskLevel = strictest_risk(policy_risk, llm_risk)

    if risk_level == "BLOCKED":
        write_audit(None, "blocked", "BLOCKED", "blocked", req.text, req.session_id, req.device_id)
        return ActionResponse(
            action_id=None,
            intent="blocked",
            params={},
            risk_level="BLOCKED",
            requires_confirmation=False,
            tts_reply="Blocked",
            matched_by=matched_by,
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            session_expired=session_expired,
        )

    missing_slots = validate_missing_slots(intent, params)
    if isinstance(llm_missing, list):
        for slot in llm_missing:
            s = str(slot).strip()
            if s and s not in missing_slots and not _str_slot(params, s):
                missing_slots.append(s)

    short_reply, default_silent = _short_reply(intent, params, missing_slots)
    final_silent = default_silent if llm_silent is None else llm_silent
    # Keep TTS strictly action-first: cap LLM replies to short phrases, never leak digits for calls
    if intent in ("call_contact", "dial_contact"):
        final_reply = short_reply
    elif matched_by == "llm" and llm_reply and len(llm_reply.split()) <= 4:
        final_reply = llm_reply.strip()
    else:
        final_reply = "" if (final_silent and matched_by == "llm") else short_reply

    if missing_slots:
        active_task = _session_store.record_turn(req.session_id, req.text, intent, params, clear_task=False)
        write_audit(None, intent, risk_level, "needs_slot", ",".join(missing_slots), req.session_id, req.device_id)
        return ActionResponse(
            action_id=None,
            intent=intent,  # type: ignore[arg-type]
            params=params,
            risk_level=risk_level,
            requires_confirmation=False,
            missing_slots=missing_slots,
            tts_reply=short_reply,
            silent_handoff=False,
            matched_by=matched_by,
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            session_expired=session_expired,
            active_task=active_task,
        )

    requires_confirmation = risk_level == "CONFIRM_REQUIRED"
    action_id: Optional[str] = None
    if requires_confirmation:
        action_id = store_pending_action(intent, params, risk_level, req.session_id)
        active_task = _session_store.record_turn(req.session_id, req.text, intent, params, clear_task=False)
        write_audit(action_id, intent, risk_level, "pending_confirmation", req.text, req.session_id, req.device_id)
        final_silent = False
    else:
        active_task = _session_store.record_turn(req.session_id, req.text, intent, params, clear_task=False)
        write_audit(None, intent, risk_level, "dispatched_safe", req.text, req.session_id, req.device_id)

    action_steps = steps if steps else [ActionStep(intent=intent, params=params)]  # type: ignore[arg-type]
    return ActionResponse(
        action_id=action_id,
        intent=intent,  # type: ignore[arg-type]
        params=params,
        steps=action_steps,
        risk_level=risk_level,
        requires_confirmation=requires_confirmation,
        missing_slots=[],
        tts_reply=final_reply,
        silent_handoff=final_silent,
        continue_autonomous=(continue_autonomous and not requires_confirmation),
        matched_by=matched_by,
        latency_ms=round((time.perf_counter() - started) * 1000, 2),
        session_expired=session_expired,
        active_task=active_task,
    )


@app.post("/command", response_model=ActionResponse)
def handle_command(req: CommandRequest):
    started = time.perf_counter()
    text = req.text.strip()

    active_task, session_expired = _session_store.get_or_hydrate(req.session_id, req.client_context)

    # 1. Cancel fast-path
    if CANCEL_PATTERNS.match(text):
        if req.pending_action_id:
            _consume_pending(req.pending_action_id, "cancel")
        _session_store.clear_task(req.session_id)
        write_audit(req.pending_action_id, "none", "SAFE", "cancelled", text, req.session_id, req.device_id)
        return ActionResponse(
            intent="none",
            risk_level="SAFE",
            requires_confirmation=False,
            tts_reply="Cancelled",
            silent_handoff=False,
            matched_by="session_control",
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            session_expired=session_expired,
            active_task=None,
        )

    # 2. Hard safety block before fast-path or LLM
    if BLOCKED_PATTERNS.search(text):
        write_audit(None, "blocked", "BLOCKED", "blocked", text, req.session_id, req.device_id)
        return ActionResponse(
            intent="blocked",
            risk_level="BLOCKED",
            requires_confirmation=False,
            tts_reply="Blocked",
            matched_by="safety_guard",
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            session_expired=session_expired,
            active_task=active_task,
        )

    # 3. Ordinal fast-path for pending contact disambiguation ("call 4th", "fourth", "last")
    raw_choices: list[ContactChoice] = list(req.pending_choices)
    choice_intent = req.pending_choice_intent
    if not raw_choices and active_task and active_task.get("pending_choices"):
        for c in active_task["pending_choices"]:
            try:
                raw_choices.append(ContactChoice(**c))
            except Exception:
                continue
        choice_intent = choice_intent or active_task.get("pending_choice_intent") or "call_contact"

    if raw_choices and not session_expired:
        idx = parse_ordinal_index(text, len(raw_choices))
        if idx is not None:
            chosen = raw_choices[idx]
            resolved_intent = choice_intent if choice_intent in RISK_POLICY else "call_contact"
            params: dict[str, Any] = {
                "contact_name": chosen.display_name,
                "phone_number": chosen.e164_number or chosen.phone_number,
            }
            if active_task and active_task.get("last_draft_message"):
                params["message"] = active_task["last_draft_message"]
            # Clear pending_choices after resolving
            _session_store.record_turn(req.session_id, text, resolved_intent, params, pending_choices=[])
            return _finalize_response(
                started=started,
                intent=resolved_intent,
                params=params,
                llm_risk=None,
                llm_reply="",
                llm_silent=None,
                steps=None,
                matched_by="ordinal_fast_path",
                req=req,
                session_expired=False,
            )

    # 4. Confirmation phrase handling
    if CONFIRM_PATTERNS.match(text):
        if req.pending_action_id and not session_expired:
            res = _consume_pending(req.pending_action_id, "approve")
            if res.status == "approved":
                _session_store.clear_task(req.session_id)
                who = _str_slot(res.params, "contact_name")
                reply = f"Calling {who}" if (res.intent == "call_contact" and who) else "Done"
                return ActionResponse(
                    action_id=res.action_id,
                    intent=res.intent or "none",  # type: ignore[arg-type]
                    params=res.params,
                    risk_level=res.risk_level or "CONFIRM_REQUIRED",
                    requires_confirmation=False,
                    tts_reply=reply,
                    silent_handoff=(res.intent != "call_contact"),
                    matched_by="session_control",
                    latency_ms=round((time.perf_counter() - started) * 1000, 2),
                    session_expired=False,
                    active_task=None,
                )
            return ActionResponse(
                intent="none",
                risk_level="SAFE",
                requires_confirmation=False,
                tts_reply="Expired",
                matched_by="session_control",
                latency_ms=round((time.perf_counter() - started) * 1000, 2),
                session_expired=True,
                active_task=None,
            )
        if session_expired:
            write_audit(None, "none", "SAFE", "stale_session_blocked", text, req.session_id, req.device_id)
            return ActionResponse(
                intent="none",
                risk_level="SAFE",
                requires_confirmation=False,
                tts_reply="Session expired",
                matched_by="session_control",
                latency_ms=round((time.perf_counter() - started) * 1000, 2),
                session_expired=True,
                active_task=None,
            )
        if active_task and active_task.get("last_intent") in CONFIRM_REQUIRED_INTENTS:
            p: dict[str, Any] = {}
            if active_task.get("last_recipient"):
                p["contact_name"] = active_task["last_recipient"]
            if active_task.get("last_phone"):
                p["phone_number"] = active_task["last_phone"]
            if active_task.get("last_draft_message"):
                p["message"] = active_task["last_draft_message"]
            return _finalize_response(
                started=started,
                intent=str(active_task["last_intent"]),
                params=p,
                llm_risk="CONFIRM_REQUIRED",
                llm_reply="",
                llm_silent=False,
                steps=None,
                matched_by="session_control",
                req=req,
                session_expired=False,
            )

    # 5. Deterministic fast-path (skip if autonomous step_count > 0 or screen_context commands)
    if req.step_count == 0:
        fast = try_fast_parse(text, active_task=active_task, pending_draft=req.pending_draft, screen_context=req.screen_context)
        if fast is not None:
            fast_intent, fast_params = fast
            if fast_intent == "none":
                return ActionResponse(
                    intent="none",
                    risk_level="SAFE",
                    requires_confirmation=False,
                    tts_reply="",
                    silent_handoff=True,
                    matched_by="fast_path",
                    latency_ms=round((time.perf_counter() - started) * 1000, 2),
                    session_expired=session_expired,
                    active_task=active_task,
                )
            return _finalize_response(
                started=started,
                intent=fast_intent,
                params=fast_params,
                llm_risk=None,
                llm_reply="",
                llm_silent=None,
                steps=None,
                matched_by="fast_path",
                req=req,
                session_expired=session_expired,
            )

    # Enforce autonomous step cap
    if req.step_count >= MAX_AUTONOMOUS_STEPS:
        write_audit(None, "none", "SAFE", "max_steps_reached", text, req.session_id, req.device_id)
        return ActionResponse(
            intent="none",
            risk_level="SAFE",
            requires_confirmation=False,
            tts_reply="Stopped",
            matched_by="safety_guard",
            latency_ms=round((time.perf_counter() - started) * 1000, 2),
            active_task=active_task,
        )

    # 6. Build concise prompt for Gemini / Adaption LLM
    parts = [f"Command: {text}"]
    if req.hypotheses:
        alt = [h for h in req.hypotheses if h.strip() and h.strip() != text][:4]
        if alt:
            parts.append(f"Other speech hypotheses: {json.dumps(alt)}")
    if req.step_count > 0:
        parts.append(f"Autonomous step: {req.step_count}/{MAX_AUTONOMOUS_STEPS}")
    turns = _session_store.get_turns(req.session_id)
    if turns:
        recent = " | ".join(f"{t['text']}->{t['intent']}" for t in turns[-MAX_SESSION_TURNS:])
        parts.append(f"Recent turns: {recent}")
    if active_task:
        compact_task = {k: v for k, v in active_task.items() if k != "pending_choices" and v}
        if compact_task:
            parts.append(f"Active task: {json.dumps(compact_task)}")
    if req.pending_draft:
        parts.append(f"Pending draft: {json.dumps(req.pending_draft)}")
    if req.screen_context and req.screen_context.nodes:
        nodes_compact = [n.model_dump(exclude_defaults=True) for n in req.screen_context.nodes[:60]]
        parts.append(f"screen_context (package={req.screen_context.packageName}): {json.dumps(nodes_compact)}")

    user_msg = "\n".join(parts)

    try:
        raw_content = _invoke_llm(SYSTEM_PROMPT, user_msg)
    except Exception as e:
        err_msg = str(e)[:400]
        logger.error("LLM call failed: %s", err_msg)
        write_audit(None, "none", "SAFE", "llm_error", err_msg, req.session_id, req.device_id)
        return JSONResponse(
            status_code=502,
            content=ActionResponse(
                intent="none",
                risk_level="SAFE",
                requires_confirmation=False,
                tts_reply="LLM error",
                matched_by="llm_error",
                latency_ms=round((time.perf_counter() - started) * 1000, 2),
                error=err_msg,
            ).model_dump(),
        )

    try:
        parsed = extract_json(raw_content)
    except Exception as e:
        err_msg = f"Invalid LLM JSON: {e} | raw={raw_content[:180]}"
        logger.error(err_msg)
        write_audit(None, "none", "SAFE", "llm_parse_error", err_msg, req.session_id, req.device_id)
        return JSONResponse(
            status_code=502,
            content=ActionResponse(
                intent="none",
                risk_level="SAFE",
                requires_confirmation=False,
                tts_reply="Parse error",
                matched_by="llm_error",
                latency_ms=round((time.perf_counter() - started) * 1000, 2),
                error=err_msg,
            ).model_dump(),
        )

    raw_intent = str(parsed.get("intent", "none")).strip()
    intent = raw_intent if raw_intent in RISK_POLICY else "none"
    params = parsed.get("params") if isinstance(parsed.get("params"), dict) else {}
    llm_reply = str(parsed.get("tts_reply") or "").strip()
    llm_silent = parsed.get("silent_handoff") if isinstance(parsed.get("silent_handoff"), bool) else None
    llm_continue = bool(parsed.get("continue_autonomous", False))
    llm_missing = parsed.get("missing_slots") if isinstance(parsed.get("missing_slots"), list) else None

    parsed_steps: list[ActionStep] = []
    if isinstance(parsed.get("steps"), list):
        for s in parsed["steps"][:4]:
            if isinstance(s, dict):
                si = str(s.get("intent", "")).strip()
                if si in RISK_POLICY:
                    sp = s.get("params") if isinstance(s.get("params"), dict) else {}
                    parsed_steps.append(ActionStep(intent=si, params=sp))  # type: ignore[arg-type]

    return _finalize_response(
        started=started,
        intent=intent,
        params=params,
        llm_risk=parsed.get("risk_level"),
        llm_reply=llm_reply,
        llm_silent=llm_silent,
        steps=parsed_steps or None,
        matched_by="llm",
        req=req,
        session_expired=session_expired,
        llm_missing=llm_missing,
        continue_autonomous=llm_continue,
    )


def _consume_pending(action_id: str, decision: Literal["approve", "cancel", "edit"]) -> ConfirmResponse:
    now = time.time()
    with _state_lock:
        _purge_expired_locked(now)
        rec = _pending_actions.pop(action_id, None)

    if rec is None:
        write_audit(action_id, "unknown", "CONFIRM_REQUIRED", "not_found_or_expired")
        return ConfirmResponse(action_id=action_id, status="expired", tts_reply="Expired")

    if decision == "cancel":
        write_audit(action_id, rec["intent"], rec["risk_level"], "cancelled", session_id=rec.get("session_id"))
        return ConfirmResponse(
            action_id=action_id, status="cancelled", intent=rec["intent"], params=rec["params"],
            risk_level=rec["risk_level"], tts_reply="Cancelled",
        )
    if decision == "edit":
        write_audit(action_id, rec["intent"], rec["risk_level"], "edit_requested", session_id=rec.get("session_id"))
        return ConfirmResponse(
            action_id=action_id, status="edit", intent=rec["intent"], params=rec["params"],
            risk_level=rec["risk_level"], tts_reply="Edit?",
        )

    write_audit(action_id, rec["intent"], rec["risk_level"], "approved", session_id=rec.get("session_id"))
    return ConfirmResponse(
        action_id=action_id, status="approved", intent=rec["intent"], params=rec["params"],
        risk_level=rec["risk_level"], tts_reply="",
    )


@app.post("/confirm", response_model=ConfirmResponse)
def confirm_action(req: ConfirmRequest):
    return _consume_pending(req.action_id, req.decision)
