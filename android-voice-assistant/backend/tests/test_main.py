import json
import os
import sys
import time
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

BACKEND_DIR = Path(__file__).resolve().parent.parent
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

import main  # noqa: E402


class BackendUnitTests(unittest.TestCase):
    def setUp(self) -> None:
        main._pending_actions.clear()
        main._session_store = main.SessionStore(ttl_seconds=300, max_turns=5)

    def test_health_endpoint_reports_provider_and_model(self) -> None:
        data = main.health()
        self.assertEqual(data["status"], "ok")
        self.assertIn("provider", data)
        self.assertIn("api_key_loaded", data)
        self.assertIn("model", data)

    def test_ordinal_selection_call_4th_never_reads_number(self) -> None:
        choices = [
            main.ContactChoice(display_name="Rahul A", phone_number="9876500001", e164_number="+919876500001"),
            main.ContactChoice(display_name="Rahul B", phone_number="9876500002", e164_number="+919876500002"),
            main.ContactChoice(display_name="Rahul C", phone_number="9876500003", e164_number="+919876500003"),
            main.ContactChoice(display_name="Rahul D", phone_number="9876500004", e164_number="+919876500004"),
            main.ContactChoice(display_name="Rahul E", phone_number="9876500005", e164_number="+919876500005"),
        ]
        res = main.handle_command(
            main.CommandRequest(
                text="call 4th",
                session_id="sess-ord",
                pending_choices=choices,
                pending_choice_intent="call_contact",
            )
        )
        self.assertEqual(res.matched_by, "ordinal_fast_path")
        self.assertEqual(res.intent, "call_contact")
        self.assertEqual(res.params.get("contact_name"), "Rahul D")
        self.assertEqual(res.params.get("phone_number"), "+919876500004")
        self.assertNotIn("98765", res.tts_reply)
        self.assertEqual(res.tts_reply, "Calling Rahul D?")

        # Also test "last"
        res_last = main.handle_command(
            main.CommandRequest(
                text="last",
                session_id="sess-ord-2",
                pending_choices=choices,
                pending_choice_intent="call_contact",
            )
        )
        self.assertEqual(res_last.params.get("contact_name"), "Rahul E")

    def test_gemini_json_mode_and_uber_screen_context(self) -> None:
        fake_response = MagicMock()
        fake_response.status_code = 200
        fake_response.json.return_value = {
            "candidates": [
                {
                    "content": {
                        "parts": [
                            {
                                "text": json.dumps(
                                    {
                                        "intent": "CLICK_NODE",
                                        "params": {"nodeId": 2, "text": "Where to?", "wait_after_ms": 900},
                                        "steps": [
                                            {"intent": "CLICK_NODE", "params": {"nodeId": 2, "text": "Where to?"}},
                                            {"intent": "WAIT_AND_RECHECK", "params": {"delay_ms": 900}},
                                        ],
                                        "risk_level": "SAFE",
                                        "requires_confirmation": False,
                                        "missing_slots": [],
                                        "tts_reply": "Searching Airport",
                                        "silent_handoff": True,
                                    }
                                )
                            }
                        ]
                    }
                }
            ]
        }

        uber_screen = main.ScreenContext(
            packageName="com.ubercab",
            nodes=[
                main.ScreenNode(nodeId=0, text="Ride", clickable=True, className="TextView"),
                main.ScreenNode(nodeId=2, text="Where to?", clickable=True, className="Button"),
            ],
        )

        with patch.dict(os.environ, {"GEMINI_API_KEY": "test-key", "LLM_PROVIDER": "gemini", "GEMINI_MODEL": "gemini-2.5-flash"}, clear=False):
            with patch.object(main._http_client, "post", return_value=fake_response) as mock_post:
                res = main.handle_command(
                    main.CommandRequest(
                        text="Search airport",
                        session_id="sess-uber",
                        screen_context=uber_screen,
                    )
                )

        # Verify strict JSON mode was sent to Gemini
        called_kwargs = mock_post.call_args.kwargs
        self.assertEqual(called_kwargs["json"]["generationConfig"]["responseMimeType"], "application/json")
        self.assertEqual(res.intent, "CLICK_NODE")
        self.assertEqual(res.params.get("nodeId"), 2)
        self.assertEqual(len(res.steps), 2)
        self.assertEqual(res.steps[1].intent, "WAIT_AND_RECHECK")
        self.assertEqual(res.risk_level, "SAFE")
        self.assertTrue(res.silent_handoff)

    def test_destructive_click_forces_confirmation(self) -> None:
        uber_confirm = main.ScreenContext(
            packageName="com.ubercab",
            nodes=[main.ScreenNode(nodeId=5, text="Confirm Ride", clickable=True, className="Button")],
        )
        fake_llm_json = json.dumps(
            {
                "intent": "CLICK_NODE",
                "params": {"nodeId": 5, "text": "Confirm Ride"},
                "risk_level": "SAFE",  # Deliberately try to downgrade
                "requires_confirmation": False,
                "missing_slots": [],
                "tts_reply": "Booking",
            }
        )
        with patch.object(main, "_invoke_llm", return_value=fake_llm_json):
            res = main.handle_command(
                main.CommandRequest(text="Book it", session_id="sess-safe", screen_context=uber_confirm)
            )
        self.assertEqual(res.risk_level, "CONFIRM_REQUIRED")
        self.assertTrue(res.requires_confirmation)
        self.assertIsNotNone(res.action_id)

    def test_meta_feedback_not_swallowed_into_whatsapp_draft(self) -> None:
        sid = "sess-meta"
        main.handle_command(main.CommandRequest(text="Draft a message to Mom", session_id=sid))
        r2 = main.handle_command(main.CommandRequest(text="don't repeat the number", session_id=sid))
        self.assertEqual(r2.intent, "none")
        self.assertTrue(r2.silent_handoff)

    def test_multiturn_whatsapp_chaining_and_smart_edit(self) -> None:
        sid = "sess-chain"
        r1 = main.handle_command(main.CommandRequest(text="Draft a message to Mom", session_id=sid))
        self.assertEqual(r1.intent, "whatsapp_send")
        self.assertIn("message", r1.missing_slots)

        r2 = main.handle_command(main.CommandRequest(text="Tell her I'll be home at 8", session_id=sid))
        self.assertEqual(r2.params.get("message"), "I'll be home at 8")
        self.assertTrue(r2.requires_confirmation)

        r3 = main.handle_command(main.CommandRequest(text="Change it to 8:30", session_id=sid, pending_action_id=r2.action_id))
        self.assertEqual(r3.params.get("message"), "I'll be home at 8:30")

        r4 = main.handle_command(main.CommandRequest(text="Yes, send it", session_id=sid, pending_action_id=r3.action_id))
        self.assertFalse(r4.requires_confirmation)
        self.assertEqual(r4.intent, "whatsapp_send")

    def test_expired_session_blocks_auto_execute(self) -> None:
        stale_ts = time.time() - 400
        ctx = main.ClientContext(last_intent="whatsapp_send", last_recipient="Mom", last_draft_message="Hi", timestamp=stale_ts)
        res = main.handle_command(main.CommandRequest(text="Yes, send it", session_id="sess-exp", client_context=ctx))
        self.assertTrue(res.session_expired)
        self.assertEqual(res.intent, "none")
        self.assertIsNone(res.action_id)

    def test_expired_pending_action_purge_does_not_deadlock(self) -> None:
        aid = main.store_pending_action("call_contact", {"contact_name": "Mom"}, "CONFIRM_REQUIRED", "s-deadlock")
        # Force expiration
        main._pending_actions[aid]["expires_at"] = time.time() - 5
        # Should purge cleanly without deadlocking _state_lock / write_audit
        res = main._consume_pending(aid, "approve")
        self.assertEqual(res.status, "expired")
        aid2 = main.store_pending_action("call_contact", {"contact_name": "Dad"}, "CONFIRM_REQUIRED", "s-deadlock")
        self.assertNotEqual(aid, aid2)

    def test_open_torch_and_first_one_ordinal(self) -> None:
        r_on = main.handle_command(main.CommandRequest(text="open torch", session_id="s-torch"))
        self.assertEqual(r_on.intent, "toggle_flashlight")
        self.assertTrue(r_on.params.get("enabled"))

        r_off = main.handle_command(main.CommandRequest(text="close torch", session_id="s-torch"))
        self.assertEqual(r_off.intent, "toggle_flashlight")
        self.assertFalse(r_off.params.get("enabled"))

        self.assertEqual(main.parse_ordinal_index("first one", 3), 0)
        self.assertEqual(main.parse_ordinal_index("the first one", 3), 0)
        self.assertEqual(main.parse_ordinal_index("1st one", 3), 0)
        self.assertEqual(main.parse_ordinal_index("pehla", 3), 0)
        self.assertEqual(main.parse_ordinal_index("dusra", 3), 1)
        self.assertEqual(main.parse_ordinal_index("chautha", 5), 3)

    def test_long_task_continue_autonomous_flag(self) -> None:
        self.assertEqual(main.MAX_AUTONOMOUS_STEPS, 12)
        fake_llm_json = json.dumps(
            {
                "intent": "open_app",
                "params": {"app_name": "Uber"},
                "steps": [
                    {"intent": "open_app", "params": {"app_name": "Uber"}},
                    {"intent": "WAIT_AND_RECHECK", "params": {"delay_ms": 1500}},
                ],
                "risk_level": "SAFE",
                "requires_confirmation": False,
                "missing_slots": [],
                "tts_reply": "Opening Uber",
                "silent_handoff": True,
                "continue_autonomous": True,
            }
        )
        with patch.object(main, "_invoke_llm", return_value=fake_llm_json):
            res = main.handle_command(main.CommandRequest(text="Open Uber and search airport", session_id="s-long"))
        self.assertTrue(res.continue_autonomous)
        self.assertEqual(len(res.steps), 2)
        self.assertEqual(res.steps[1].intent, "WAIT_AND_RECHECK")


if __name__ == "__main__":
    unittest.main()
