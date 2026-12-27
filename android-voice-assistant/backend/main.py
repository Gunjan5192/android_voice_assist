import json
import os
import re
from typing import Literal, Optional
from dotenv import load_dotenv
from fastapi import FastAPI, HTTPException
from langchain_openai import ChatOpenAI
from pydantic import BaseModel, Field

load_dotenv()

app = FastAPI(title="Android Assistant Brain")

llm = ChatOpenAI(
    model="glm-5.3-flash",
    api_key=os.getenv("ADAPTION_API_KEY"),
    base_url=os.getenv("ADAPTION_BASE_URL", "https://api.prod.adaptionlabs.ai/api/v1"),
    temperature=0,
)

SYSTEM_PROMPT = """You are a fast, concise Android voice assistant.
Analyze the user's spoken command and pick the single best action:
- "call_contact": params={"contact_name": "Name"} (or "phone_number" if spoken as digits)
- "open_app": params={"app_name": "WhatsApp"}
- "set_alarm": params={"hour": 7, "minute": 30, "label": "Wake up"}
- "send_sms": params={"contact_name": "Name", "message": "Text body"}
- "toggle_flashlight": params={"enabled": true} (use true for on, false for off)
- "toggle_setting": params={"setting": "wifi" | "mobile_data" | "bluetooth", "enabled": true}
- "open_camera": params={"lens": "back" | "front"}
- "ui_automate": params={"goal": "Describe what to tap/type on screen"}
- "none": for normal Q&A that needs no phone action

Keep `speech` short (1-2 sentences) because it will be read aloud via TTS.
Return ONLY a raw JSON object (no markdown fences, no extra text) in this exact format:
{"speech": "Turning on the flashlight.", "action": "toggle_flashlight", "params": {"enabled": true}}"""


class CommandRequest(BaseModel):
    text: str
    screen_context: Optional[str] = None


class ActionResponse(BaseModel):
    speech: str = Field(description="Short spoken response for Android TTS")
    action: Literal[
        "call_contact",
        "open_app",
        "set_alarm",
        "send_sms",
        "toggle_flashlight",
        "toggle_setting",
        "open_camera",
        "ui_automate",
        "none",
    ]
    params: dict = Field(default_factory=dict)


def extract_json(raw_text: str) -> dict:
    # Strip thinking tags or markdown fences if the model emits them
    cleaned = re.sub(r"<think>.*?</think>", "", raw_text, flags=re.DOTALL).strip()
    match = re.search(r"\{.*\}", cleaned, re.DOTALL)
    if not match:
        raise ValueError(f"No JSON object found in model output: {cleaned}")
    return json.loads(match.group(0))


@app.post("/command", response_model=ActionResponse)
def handle_command(req: CommandRequest):
    user_msg = req.text
    if req.screen_context:
        user_msg += f"\n\nCurrent screen elements:\n{req.screen_context}"

    response = llm.invoke([
        ("system", SYSTEM_PROMPT),
        ("human", user_msg),
    ])

    raw_content = response.content if isinstance(response.content, str) else str(response.content)
    try:
        parsed_data = extract_json(raw_content)
        return ActionResponse.model_validate(parsed_data)
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Failed to parse model output: {e}")