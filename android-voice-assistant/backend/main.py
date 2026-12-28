import json
import os
import re
import threading
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Literal, Optional

from dotenv import load_dotenv
from fastapi import FastAPI, HTTPException
from langchain_openai import ChatOpenAI
from pydantic import BaseModel, Field

load_dotenv()

app = FastAPI(title="Android Assistant Brain (Safety-First)")

PENDING_TTL_SECONDS = 20
AUDIT_LOG_PATH = Path(__file__).with_name("audit.log.jsonl")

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
    "blocked",
    "none",
]

# Server-side risk policy (NEVER trust the LLM alone to downgrade risk)
RISK_POLICY: dict[str, RiskLevel] = {
    # SAFE: execute immediately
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
    "none": "SAFE",
    # CONFIRM_REQUIRED: mandatory Siri-style read-back + single-use token
    "whatsapp_send": "CONFIRM_REQUIRED",
    "send_sms": "CONFIRM_REQUIRED",
    "call_contact": "CONFIRM_REQUIRED",
    "create_calendar_event": "CONFIRM_REQUIRED",
    # BLOCKED: never automate
    "blocked": "BLOCKED",
}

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
    r"^\s*(cancel|stop|never\s*mind|abort|forget\s*it|no\s+thanks|don'?t\s+send|nah|no)\s*[.!?]*\s*$",
    re.IGNORECASE,
)

CONFIRM_PATTERNS = re.compile(
    r"^\s*(yes|yep|yeah|send|send\s+it|confirm|go\s+ahead|do\s+it|call|place\s+it|create\s+it|okay\s+send|ok\s+send|sure|proceed)\s*[.!?]*\s*$",
    re.IGNORECASE,
)

EDIT_PREFIX_PATTERN = re.compile(
    r"^\s*(change|edit|make|update|replace)(\s+(the\s+)?(message|text|it))?\s+(to|with)\s+(.+)$",
    re.IGNORECASE,
)

SYSTEM_PROMPT = """You are a fast, friendly, Siri-like personal Android voice assistant.
Analyze the user's spoken command and pick the single best intent from this tool registry.

INTENTS & PARAMS:
1. "whatsapp_send" [CONFIRM_REQUIRED]:
   params={"contact_name": "Name", "phone_number": "optional digits", "message": "Text body"}
   - If recipient OR message is missing, include them in `missing_slots` (e.g. ["message"] or ["contact_name", "message"]) and ask concisely in `tts_reply`.
   - If complete, write a natural read-back confirmation in `tts_reply`, e.g. "I'm ready to send a WhatsApp message to Rahul saying 'I'm on my way.' Should I send it?"
2. "youtube_search" [SAFE]: params={"query": "search terms"}
3. "youtube_play" [SAFE]: params={"query": "song or video title"}
4. "web_search" [SAFE]: params={"query": "search terms"}
5. "open_url" [SAFE]: params={"url": "https://..."}
6. "dial_contact" [SAFE]: params={"contact_name": "Name", "phone_number": "optional digits"}
   - Use for "dial" or opening the keypad/dialer without immediately placing the call.
7. "call_contact" [CONFIRM_REQUIRED]: params={"contact_name": "Name", "phone_number": "optional digits"}
   - Use for "call Rahul" (direct ACTION_CALL). Always ask confirmation in `tts_reply`.
8. "send_sms" [CONFIRM_REQUIRED]: params={"contact_name": "Name", "phone_number": "optional digits", "message": "Text body"}
   - Ask for missing slots if incomplete, or read back before confirming.
9. "set_alarm" [SAFE]: params={"hour": 7, "minute": 30, "label": "Wake up"} (24-hour format)
10. "set_timer" [SAFE]: params={"seconds": 300, "label": "Pasta"}
11. "open_app" [SAFE]: params={"app_name": "WhatsApp"}
12. "maps_search" [SAFE]: params={"query": "coffee shops near me"}
13. "maps_navigate" [SAFE]: params={"destination": "IIT Kanpur"}
14. "adjust_volume" [SAFE]: params={"direction": "up"|"down"|"mute"|"unmute"|"set", "level": 50, "stream": "media"|"ring"|"alarm"}
15. "toggle_flashlight" [SAFE]: params={"enabled": true|false}
16. "media_control" [SAFE]: params={"command": "play"|"pause"|"toggle"|"next"|"previous"}
17. "open_settings" [SAFE]: params={"setting": "wifi"|"mobile_data"|"bluetooth"|"display"|"sound"|"general"}
18. "open_camera" [SAFE]: params={"lens": "back"|"front"}
19. "create_calendar_event" [CONFIRM_REQUIRED]: params={"title": "Team Sync", "start_time_iso": "YYYY-MM-DDTHH:MM", "duration_minutes": 60, "location": "optional"}
    - Missing `title` -> add "title" to `missing_slots`.
20. "blocked" [BLOCKED]: Use for banking/UPI/payments, OTPs, password managers, factory/security settings, app uninstalls, or file deletions. Politely refuse in `tts_reply`.
21. "none" [SAFE]: For normal Q&A, greetings, or unsupported tasks (give a concise friendly `tts_reply`).

MULTI-TURN SLOT FILLING:
If a previous draft is provided in the user message, merge the new user reply into that draft and update `missing_slots`.

SAFETY & STYLE RULES:
- Never include raw JSON or markdown fences in `tts_reply`.
- Keep `tts_reply` short (1-2 natural spoken sentences).
- Return ONLY a raw JSON object matching this exact schema:
{
  "action_id": null,
  "intent": "whatsapp_send",
  "params": {"contact_name": "Rahul", "message": "I'm on my way"},
  "risk_level": "CONFIRM_REQUIRED",
  "requires_confirmation": true,
  "missing_slots": [],
  "tts_reply": "I'm ready to send a WhatsApp message to Rahul saying 'I'm on my way.' Should I send it?"
}"""


def _build_llm() -> ChatOpenAI:
    api_key = os.getenv("ADAPTION_API_KEY")
    if not api_key:
        raise RuntimeError("ADAPTION_API_KEY is not set. Add it to backend/.env.")
    return ChatOpenAI(
        model=os.getenv("ADAPTION_MODEL", "glm-5.3-flash"),
        api_key=api_key,
        base_url=os.getenv("ADAPTION_BASE_URL", "https://api.prod.adaptionlabs.ai/api/v1"),
        temperature=0,
    )


_llm_instance: Optional[ChatOpenAI] = None
_state_lock = threading.Lock()
_pending_actions: dict[str, dict[str, Any]] = {}


def get_llm() -> ChatOpenAI:
    global _llm_instance
    if _llm_instance is None:
        _llm_instance = _build_llm()
    return _llm_instance


def write_audit(action_id: Optional[str], intent: str, risk_level: str, status: str, detail: str = "") -> None:
    entry = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "action_id": action_id,
        "intent": intent,
        "risk_level": risk_level,
        "status": status,
        "detail": detail[:160],
    }
    try:
        with _state_lock:
            with AUDIT_LOG_PATH.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps(entry) + "\n")
    except Exception:
        pass


def _purge_expired_locked(now: float) -> None:
    expired = [aid for aid, rec in _pending_actions.items() if rec["expires_at"] <= now]
    for aid in expired:
        rec = _pending_actions.pop(aid)
        write_audit(aid, rec["intent"], rec["risk_level"], "expired", "20s TTL exceeded")


def store_pending_action(intent: str, params: dict[str, Any], risk_level: RiskLevel) -> str:
    action_id = str(uuid.uuid4())
    now = time.time()
    with _state_lock:
        _purge_expired_locked(now)
        _pending_actions[action_id] = {
            "action_id": action_id,
            "intent": intent,
            "params": params,
            "risk_level": risk_level,
            "expires_at": now + PENDING_TTL_SECONDS,
            "used": False,
        }
    return action_id


class CommandRequest(BaseModel):
    text: str = Field(min_length=1, max_length=1000)
    session_id: Optional[str] = None
    pending_action_id: Optional[str] = None
    pending_draft: Optional[dict[str, Any]] = None


class ActionResponse(BaseModel):
    action_id: Optional[str] = None
    intent: IntentName
    params: dict[str, Any] = Field(default_factory=dict)
    risk_level: RiskLevel
    requires_confirmation: bool
    missing_slots: list[str] = Field(default_factory=list)
    tts_reply: str = Field(description="Short natural spoken reply for Android TTS")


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


def extract_json(raw_text: str) -> dict[str, Any]:
    cleaned = re.sub(r"<think>.*?</think>", "", raw_text, flags=re.DOTALL).strip()
    cleaned = re.sub(r"^```(?:json)?\s*|\s*```$", "", cleaned, flags=re.DOTALL).strip()
    match = re.search(r"\{.*\}", cleaned, re.DOTALL)
    if not match:
        raise ValueError(f"No JSON object found in model output: {cleaned}")
    return json.loads(match.group(0))


def _str_slot(params: dict[str, Any], key: str) -> str:
    val = params.get(key)
    return str(val).strip() if val is not None else ""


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
    return missing


def build_readback(intent: str, params: dict[str, Any], missing: list[str], fallback: str) -> str:
    if missing:
        slot = missing[0]
        if intent == "whatsapp_send":
            if slot == "contact_name":
                return "Who should I send the WhatsApp message to?"
            if slot == "message":
                who = _str_slot(params, "contact_name") or _str_slot(params, "phone_number")
                return f"What should I say to {who} on WhatsApp?"
        if intent == "send_sms":
            if slot == "contact_name":
                return "Who would you like me to text?"
            if slot == "message":
                who = _str_slot(params, "contact_name") or _str_slot(params, "phone_number")
                return f"What message should I send to {who}?"
        if intent in ("call_contact", "dial_contact"):
            return "Who would you like me to call?"
        if intent == "create_calendar_event":
            return "What should I title the calendar event?"
        return fallback or f"Could you tell me the {slot.replace('_', ' ')}?"

    if intent == "whatsapp_send":
        who = _str_slot(params, "contact_name") or _str_slot(params, "phone_number")
        msg = _str_slot(params, "message")
        return f"I'm ready to send a WhatsApp message to {who} saying '{msg}'. Should I send it?"
    if intent == "send_sms":
        who = _str_slot(params, "contact_name") or _str_slot(params, "phone_number")
        msg = _str_slot(params, "message")
        return f"I'm ready to draft a text to {who} saying '{msg}'. Should I open it?"
    if intent == "call_contact":
        who = _str_slot(params, "contact_name") or _str_slot(params, "phone_number")
        return f"Should I place a call to {who} now?"
    if intent == "create_calendar_event":
        title = _str_slot(params, "title")
        when = _str_slot(params, "start_time_iso")
        if when:
            return f"I'm ready to create a calendar event '{title}' at {when}. Should I open it?"
        return f"I'm ready to create a calendar event titled '{title}'. Should I open it?"
    return fallback


def strictest_risk(server_risk: RiskLevel, llm_risk: Optional[str]) -> RiskLevel:
    if llm_risk not in RISK_ORDER:
        return server_risk
    return server_risk if RISK_ORDER[server_risk] >= RISK_ORDER[llm_risk] else llm_risk  # type: ignore[return-value]


@app.get("/health")
def health():
    return {"status": "ok", "pending_ttl_seconds": PENDING_TTL_SECONDS}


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


@app.post("/command", response_model=ActionResponse)
def handle_command(req: CommandRequest):
    text = req.text.strip()

    # 1. Deterministic cancel fast-path (kill switch)
    if CANCEL_PATTERNS.match(text):
        if req.pending_action_id:
            _consume_pending(req.pending_action_id, "cancel")
        write_audit(req.pending_action_id, "none", "SAFE", "cancelled", text)
        return ActionResponse(
            action_id=None,
            intent="none",
            params={},
            risk_level="SAFE",
            requires_confirmation=False,
            missing_slots=[],
            tts_reply="Okay, cancelled.",
        )

    # 2. Deterministic safety guardrail BEFORE calling the LLM
    if BLOCKED_PATTERNS.search(text):
        write_audit(None, "blocked", "BLOCKED", "blocked", text)
        return ActionResponse(
            action_id=None,
            intent="blocked",
            params={},
            risk_level="BLOCKED",
            requires_confirmation=False,
            missing_slots=[],
            tts_reply="I can't automate payments, security settings, passwords, uninstalls, or deletions for your safety.",
        )

    # 3. Handle quick confirmation/edit when a pending token is attached
    if req.pending_action_id and CONFIRM_PATTERNS.match(text):
        res = _consume_pending(req.pending_action_id, "approve")
        if res.status == "approved":
            return ActionResponse(
                action_id=res.action_id,
                intent=res.intent or "none",  # type: ignore[arg-type]
                params=res.params,
                risk_level=res.risk_level or "CONFIRM_REQUIRED",
                requires_confirmation=False,
                missing_slots=[],
                tts_reply=res.tts_reply,
            )
        return ActionResponse(
            action_id=None,
            intent="none",
            params={},
            risk_level="SAFE",
            requires_confirmation=False,
            missing_slots=[],
            tts_reply=res.tts_reply,
        )

    # 4. Ask the LLM to parse the command into structured JSON (NO screen_context scraping)
    user_msg = text
    if req.pending_draft:
        user_msg += f"\n\nPrevious incomplete draft to merge into:\n{json.dumps(req.pending_draft)}"

    try:
        llm = get_llm()
        response = llm.invoke([
            ("system", SYSTEM_PROMPT),
            ("human", user_msg),
        ])
    except RuntimeError as e:
        raise HTTPException(status_code=503, detail=str(e))
    except Exception as e:
        raise HTTPException(status_code=502, detail=f"LLM request failed: {e}")

    raw_content = response.content if isinstance(response.content, str) else str(response.content)
    try:
        parsed = extract_json(raw_content)
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Failed to parse model output: {e}")

    raw_intent = str(parsed.get("intent", "none")).strip()
    intent = raw_intent if raw_intent in RISK_POLICY else "none"
    params = parsed.get("params") if isinstance(parsed.get("params"), dict) else {}
    llm_reply = str(parsed.get("tts_reply") or parsed.get("speech") or "Okay.").strip()

    # Check blocked settings panel
    if intent == "open_settings":
        setting_name = _str_slot(params, "setting").lower()
        if setting_name in BLOCKED_SETTINGS:
            write_audit(None, "blocked", "BLOCKED", "blocked", f"open_settings:{setting_name}")
            return ActionResponse(
                action_id=None,
                intent="blocked",
                params={"setting": setting_name},
                risk_level="BLOCKED",
                requires_confirmation=False,
                missing_slots=[],
                tts_reply="I can't open sensitive security or reset settings automatically.",
            )

    # Enforce server-side risk tier (can only escalate, never downgrade)
    policy_risk = RISK_POLICY[intent]
    risk_level: RiskLevel = strictest_risk(policy_risk, parsed.get("risk_level"))

    if risk_level == "BLOCKED":
        write_audit(None, "blocked", "BLOCKED", "blocked", text)
        return ActionResponse(
            action_id=None,
            intent="blocked",
            params={},
            risk_level="BLOCKED",
            requires_confirmation=False,
            missing_slots=[],
            tts_reply=llm_reply or "I can't perform that action for your safety.",
        )

    # Server-side slot completeness check
    missing_slots = validate_missing_slots(intent, params)
    # Also respect LLM-identified missing slots if present
    llm_missing = parsed.get("missing_slots")
    if isinstance(llm_missing, list):
        for slot in llm_missing:
            s = str(slot).strip()
            if s and s not in missing_slots and not _str_slot(params, s):
                missing_slots.append(s)

    if missing_slots:
        tts_reply = build_readback(intent, params, missing_slots, llm_reply)
        write_audit(None, intent, risk_level, "needs_slot", ",".join(missing_slots))
        return ActionResponse(
            action_id=None,
            intent=intent,  # type: ignore[arg-type]
            params=params,
            risk_level=risk_level,
            requires_confirmation=False,
            missing_slots=missing_slots,
            tts_reply=tts_reply,
        )

    requires_confirmation = risk_level == "CONFIRM_REQUIRED"
    action_id: Optional[str] = None
    if requires_confirmation:
        action_id = store_pending_action(intent, params, risk_level)
        tts_reply = build_readback(intent, params, [], llm_reply)
        write_audit(action_id, intent, risk_level, "pending_confirmation", text)
    else:
        tts_reply = llm_reply
        write_audit(None, intent, risk_level, "dispatched_safe", text)

    return ActionResponse(
        action_id=action_id,
        intent=intent,  # type: ignore[arg-type]
        params=params,
        risk_level=risk_level,
        requires_confirmation=requires_confirmation,
        missing_slots=[],
        tts_reply=tts_reply,
    )


def _consume_pending(action_id: str, decision: Literal["approve", "cancel", "edit"]) -> ConfirmResponse:
    now = time.time()
    with _state_lock:
        _purge_expired_locked(now)
        rec = _pending_actions.pop(action_id, None)

    if rec is None:
        write_audit(action_id, "unknown", "CONFIRM_REQUIRED", "not_found_or_expired")
        return ConfirmResponse(
            action_id=action_id,
            status="expired",
            tts_reply="That confirmation expired. Please say the command again.",
        )

    if decision == "cancel":
        write_audit(action_id, rec["intent"], rec["risk_level"], "cancelled")
        return ConfirmResponse(
            action_id=action_id,
            status="cancelled",
            intent=rec["intent"],
            params=rec["params"],
            risk_level=rec["risk_level"],
            tts_reply="Okay, cancelled.",
        )

    if decision == "edit":
        write_audit(action_id, rec["intent"], rec["risk_level"], "edit_requested")
        return ConfirmResponse(
            action_id=action_id,
            status="edit",
            intent=rec["intent"],
            params=rec["params"],
            risk_level=rec["risk_level"],
            tts_reply="Sure, what would you like to change?",
        )

    write_audit(action_id, rec["intent"], rec["risk_level"], "approved")
    return ConfirmResponse(
        action_id=action_id,
        status="approved",
        intent=rec["intent"],
        params=rec["params"],
        risk_level=rec["risk_level"],
        tts_reply="Okay, doing it now.",
    )


@app.post("/confirm", response_model=ConfirmResponse)
def confirm_action(req: ConfirmRequest):
    return _consume_pending(req.action_id, req.decision)
