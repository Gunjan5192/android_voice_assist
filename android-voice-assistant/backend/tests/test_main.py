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
        self.assertEqual(main.MAX_AUTONOMOUS_STEPS, 18)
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

    def test_play_media_and_whatsapp_call_schemas(self) -> None:
        with patch.object(main, "resolve_youtube_video_id", return_value="BddP6PYo2gs"):
            r_play = main.handle_command(main.CommandRequest(text="play Kesariya", session_id="s-play"))
        self.assertEqual(r_play.intent, "PLAY_MEDIA")
        self.assertEqual(r_play.params.get("query"), "Kesariya")
        self.assertEqual(r_play.params.get("platform"), "youtube")
        self.assertEqual(r_play.params.get("video_id"), "BddP6PYo2gs")
        self.assertEqual(r_play.params.get("video_url"), "https://www.youtube.com/watch?v=BddP6PYo2gs")
        self.assertEqual(r_play.steps[0].params.get("video_id"), "BddP6PYo2gs")
        self.assertEqual(r_play.risk_level, "SAFE")

        r_audio = main.handle_command(main.CommandRequest(text="call Rahul on WhatsApp", session_id="s-wa-call"))
        self.assertEqual(r_audio.intent, "WHATSAPP_AUDIO_CALL")
        self.assertEqual(r_audio.params.get("contact_name"), "Rahul")
        self.assertEqual(r_audio.risk_level, "CONFIRM_REQUIRED")
        self.assertTrue(r_audio.requires_confirmation)

        r_video = main.handle_command(main.CommandRequest(text="video call Mom on WhatsApp", session_id="s-wa-vc"))
        self.assertEqual(r_video.intent, "WHATSAPP_VIDEO_CALL")
        self.assertEqual(r_video.params.get("contact_name"), "Mom")
        self.assertEqual(r_video.risk_level, "CONFIRM_REQUIRED")
        self.assertTrue(r_video.requires_confirmation)

    def test_compound_3_task_command_returns_ordered_steps(self) -> None:
        fake_llm_json = json.dumps(
            {
                "intent": "open_app",
                "params": {"app_name": "WhatsApp"},
                "steps": [
                    {"intent": "open_app", "params": {"app_name": "WhatsApp"}, "wait_ms": 1500, "requires_screen_check": False},
                    {"intent": "whatsapp_send", "params": {"contact_name": "Mom", "message": "I reached"}, "wait_ms": 500},
                    {"intent": "PLAY_MEDIA", "params": {"query": "Kesariya", "platform": "youtube"}},
                ],
                "risk_level": "SAFE",
                "requires_confirmation": False,
                "missing_slots": [],
                "tts_reply": "",
                "silent_handoff": True,
                "continue_autonomous": False,
            }
        )
        with patch.object(main, "_invoke_llm", return_value=fake_llm_json):
            res = main.handle_command(
                main.CommandRequest(
                    text="Open WhatsApp, message Mom I reached, and play Kesariya on YouTube",
                    session_id="s-multi-3",
                )
            )
        self.assertEqual([s.intent for s in res.steps], ["open_app", "whatsapp_send", "PLAY_MEDIA"])
        self.assertEqual(res.steps[0].wait_ms, 1500)
        self.assertEqual(res.steps[2].params.get("query"), "Kesariya")

    def test_play_this_video_routes_to_whatsapp_play_video(self) -> None:
        for phrase in ("play this video", "play video", "play first video"):
            r = main.handle_command(main.CommandRequest(text=phrase, session_id="s-wa-vid"))
            self.assertEqual(r.intent, "WHATSAPP_PLAY_VIDEO")
            self.assertEqual(r.risk_level, "SAFE")
            self.assertEqual(r.matched_by, "fast_path")

    def test_extract_youtube_video_id_skips_ads_and_shorts(self) -> None:
        sample_html = (
            '{"adSlotRenderer":{},"videoRenderer":{"videoId":"ADVIDEO0001"}}'
            '{"reelItemRenderer":{"videoId":"SHORTVID001"}}'
            '{"videoRenderer":{"videoId":"REALVID1234","navigationEndpoint":{"url":"/watch?v=REALVID1234"}}}'
        )
        self.assertEqual(main.extract_first_youtube_video_id(sample_html), "REALVID1234")

    def test_agent_step_returns_valid_response_with_verification(self) -> None:
        fake_agent_json = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Search bar opened",
                "status": "CONTINUE",
                "next_action": {
                    "type": "TYPE_TEXT",
                    "target_node_id": 2,
                    "bounds": [40, 200, 980, 320],
                    "text": "Kanpur Central",
                    "wait_ms": 1000,
                },
                "user_prompt": None,
                "tts_reply": "",
            }
        )
        req = main.AgentStepRequest(
            session_id="agent-1",
            goal="Book an Uber to Kanpur Central",
            step_number=2,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.ubercab",
                screen_hash="abc123",
                nodes=[main.UiNode(id=2, text="", editable=True, bounds=[40, 200, 980, 320])],
            ),
            previous_action=main.AgentAction(type="CLICK_NODE", target_node_id=1, bounds=[40, 200, 980, 320], text="Where to?"),
            previous_action_result="SUCCESS",
        )
        with patch.object(main, "_invoke_llm", return_value=fake_agent_json):
            res = main.agent_step(req)
        self.assertTrue(res.previous_step_verified)
        self.assertEqual(res.verification_note, "Search bar opened")
        self.assertEqual(res.status, "CONTINUE")
        self.assertIsNotNone(res.next_action)
        self.assertEqual(res.next_action.type, "TYPE_TEXT")

    def test_agent_step_adapts_on_screen_unchanged_and_gates_financial_clicks(self) -> None:
        # 1. LLM repeats same CLICK_NODE after SCREEN_UNCHANGED -> server adapts to TAP_COORDS!
        repeated_click = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Trying again",
                "status": "CONTINUE",
                "next_action": {"type": "CLICK_NODE", "target_node_id": 1, "bounds": [10, 20, 300, 120], "text": "Where to?"},
            }
        )
        req_unchanged = main.AgentStepRequest(
            session_id="agent-2",
            goal="Search airport",
            step_number=2,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.ubercab",
                screen_hash="samehash",
                nodes=[main.UiNode(id=1, text="Where to?", clickable=True, bounds=[10, 20, 300, 120])],
            ),
            previous_action=main.AgentAction(type="CLICK_NODE", target_node_id=1, bounds=[10, 20, 300, 120], text="Where to?"),
            previous_action_result="SCREEN_UNCHANGED",
        )
        with patch.object(main, "_invoke_llm", return_value=repeated_click):
            res = main.agent_step(req_unchanged)
        self.assertFalse(res.previous_step_verified)
        self.assertEqual(res.next_action.type, "TAP_COORDS")
        self.assertEqual(res.next_action.bounds, [10, 20, 300, 120])

        # 2. Financial click forces CONFIRM_REQUIRED even if LLM returned CONTINUE
        financial_json = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Cart ready",
                "status": "CONTINUE",
                "next_action": {"type": "CLICK_NODE", "target_node_id": 9, "bounds": [20, 900, 900, 1020]},
            }
        )
        req_pay = main.AgentStepRequest(
            session_id="agent-3",
            goal="Order 1L milk on Zepto",
            step_number=4,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.zepto.consumer",
                screen_hash="payhash",
                nodes=[main.UiNode(id=9, text="Place Order", clickable=True, bounds=[20, 900, 900, 1020])],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=financial_json):
            res_pay = main.agent_step(req_pay)
        self.assertEqual(res_pay.status, "CONFIRM_REQUIRED")
        self.assertIsNotNone(res_pay.user_prompt)

    def test_agent_step_uses_gemini_agent_model_with_zero_thinking_budget(self) -> None:
        fake_http_resp = MagicMock()
        fake_http_resp.status_code = 200
        fake_http_resp.json.return_value = {
            "candidates": [
                {
                    "content": {
                        "parts": [
                            {
                                "text": json.dumps(
                                    {
                                        "previous_step_verified": True,
                                        "verification_note": "Settings opened",
                                        "status": "CONTINUE",
                                        "next_action": {"type": "CLICK_NODE", "target_node_id": 1, "text": "Battery"},
                                    }
                                )
                            }
                        ]
                    }
                }
            ]
        }
        with patch.dict(
            os.environ,
            {
                "GEMINI_API_KEY": "test-key",
                "LLM_PROVIDER": "gemini",
                "GEMINI_AGENT_MODEL": "gemini-2.5-flash",
                "GEMINI_FAST_MODEL": "gemini-2.5-flash-lite",
            },
            clear=False,
        ):
            health = main.health()
            self.assertEqual(health["agent_model"], "gemini-2.5-flash")
            self.assertEqual(health["fast_model"], "gemini-2.5-flash-lite")

            with patch.object(main._http_client, "post", return_value=fake_http_resp) as mock_post:
                req = main.AgentStepRequest(
                    session_id="agent-model-test",
                    goal="Open Battery settings",
                    step_number=2,
                    current_screen=main.AgentScreenSnapshot(
                        package_name="com.android.settings",
                        screen_hash="h1",
                        nodes=[main.UiNode(id=1, text="Battery", clickable=True, bounds=[10, 200, 900, 300])],
                    ),
                )
                res = main.agent_step(req)

        called_url = mock_post.call_args.args[0]
        called_gen_cfg = mock_post.call_args.kwargs["json"]["generationConfig"]
        self.assertIn("gemini-2.5-flash:generateContent", called_url)
        self.assertEqual(called_gen_cfg["responseMimeType"], "application/json")
        self.assertEqual(called_gen_cfg["thinkingConfig"], {"thinkingBudget": 0})
        self.assertEqual(res.status, "CONTINUE")
        self.assertEqual(res.next_action.type, "CLICK_NODE")

    def test_adaption_model_chain_and_fallback_on_timeout(self) -> None:
        import httpx as _httpx

        ok_resp = MagicMock()
        ok_resp.status_code = 200
        ok_resp.json.return_value = {
            "choices": [
                {
                    "message": {
                        "content": json.dumps(
                            {
                                "previous_step_verified": True,
                                "verification_note": "Opened Blinkit",
                                "status": "CONTINUE",
                                "next_action": {"type": "CLICK_NODE", "target_node_id": 1, "text": "Search"},
                            }
                        )
                    }
                }
            ]
        }
        with patch.dict(
            os.environ,
            {"ADAPTION_API_KEY": "test-adapt-key", "GEMINI_API_KEY": "", "LLM_PROVIDER": "adaption"},
            clear=False,
        ):
            cfg = main._get_llm_config(role="agent")
            self.assertEqual(cfg["model"], "gemma-4-26b-a4b-it")
            self.assertEqual(cfg["agent_fallback_models"], ["qwen-SEA-LION-v5-397b-a17b-plus", "qwen4-35b-a3b"])

            # First model times out -> automatically falls back to qwen-SEA-LION-v5-397b-a17b-plus!
            with patch.object(
                main._http_client,
                "post",
                side_effect=[_httpx.ReadTimeout("timed out"), ok_resp],
            ) as mock_post:
                out = main._invoke_llm("sys", "user", role="agent")
            self.assertEqual(mock_post.call_count, 2)
            self.assertEqual(mock_post.call_args_list[0].kwargs["json"]["model"], "gemma-4-26b-a4b-it")
            self.assertEqual(mock_post.call_args_list[0].kwargs["json"]["max_tokens"], 1200)
            self.assertEqual(mock_post.call_args_list[1].kwargs["json"]["model"], "qwen-SEA-LION-v5-397b-a17b-plus")
            self.assertIn("CLICK_NODE", out)

    def test_agent_step_fails_fast_on_empty_screen_after_step_1(self) -> None:
        req = main.AgentStepRequest(
            session_id="agent-empty",
            goal="Open Blinkit and add milk to cart",
            step_number=2,
            current_screen=main.AgentScreenSnapshot(
                package_name="",
                screen_hash="empty_2",
                nodes=[],
            ),
            previous_action=main.AgentAction(type="OPEN_APP", text="Blinkit"),
            previous_action_result="SUCCESS",
        )
        with patch.object(main, "_invoke_llm") as mock_llm:
            res = main.agent_step(req)
        mock_llm.assert_not_called()
        self.assertEqual(res.status, "FAILED")
        self.assertIn("Accessibility", res.verification_note)

    def test_agent_plan_returns_fast_playbooks_for_blinkit_and_uber(self) -> None:
        with patch.object(main, "_invoke_llm") as mock_llm:
            p_blinkit = main.agent_plan(main.AgentPlanRequest(session_id="p1", goal="Open blanket and add 1L milk to cart"))
            mock_llm.assert_not_called()
        self.assertEqual(p_blinkit.source, "playbook")
        self.assertEqual(p_blinkit.plan[0].type, "OPEN_APP")
        self.assertEqual(p_blinkit.plan[0].text, "Blinkit")
        self.assertEqual(p_blinkit.plan[1].type, "DISMISS_POPUP")
        self.assertTrue(p_blinkit.plan[1].optional)
        self.assertTrue(any(s.type == "TYPE_TEXT" and s.text == "1L milk" for s in p_blinkit.plan))
        self.assertTrue(any(s.type == "CLICK_TEXT" and "ADD" in s.match_texts for s in p_blinkit.plan))

        p_bms = main.agent_plan(main.AgentPlanRequest(session_id="p2", goal="Open BookMyShow and search king"))
        self.assertEqual(p_bms.source, "playbook")
        self.assertEqual(p_bms.plan[0].text, "BookMyShow")
        self.assertEqual(p_bms.plan[-1].type, "CLICK_TEXT")
        self.assertIn("king", p_bms.plan[-1].match_texts)

    def test_agent_step_popup_and_anti_scroll_guards(self) -> None:
        # 1. LLM proposes SCROLL while a popup close button is visible -> clicks close button instead!
        scroll_json = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Trying scroll",
                "status": "CONTINUE",
                "next_action": {"type": "SCROLL", "direction": "DOWN"},
            }
        )
        req_popup = main.AgentStepRequest(
            session_id="g1",
            goal="Open Blinkit and add milk to cart",
            step_number=2,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.grofers.customerapp",
                screen_hash="h_pop",
                nodes=[
                    main.UiNode(id=7, desc="Close", clickable=True, is_close_button=True, bounds=[940, 120, 1040, 220]),
                    main.UiNode(id=1, text="Offer", clickable=True, bounds=[100, 400, 900, 1200]),
                ],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=scroll_json):
            r_pop = main.agent_step(req_popup)
        self.assertEqual(r_pop.next_action.type, "CLICK_NODE")
        self.assertEqual(r_pop.next_action.target_node_id, 7)

        # 2. LLM proposes SCROLL while matching search result is already visible -> clicks result instead!
        req_result = main.AgentStepRequest(
            session_id="g2",
            goal="Open BookMyShow and search king",
            step_number=5,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.bt.bms",
                screen_hash="h_res",
                nodes=[
                    main.UiNode(id=2, text="Search movies", editable=True, clickable=True, bounds=[40, 120, 1000, 240]),
                    main.UiNode(id=4, text="King | Movie", clickable=True, bounds=[40, 300, 1000, 460]),
                ],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=scroll_json):
            r_res = main.agent_step(req_result)
        self.assertEqual(r_res.next_action.type, "CLICK_NODE")
        self.assertEqual(r_res.next_action.target_node_id, 4)

    def test_platform_aware_whatsapp_calls_and_no_google_fallback_for_in_app_search(self) -> None:
        r_via = main.handle_command(main.CommandRequest(text="call Mom via WhatsApp", session_id="p-wa-1"))
        self.assertEqual(r_via.intent, "WHATSAPP_AUDIO_CALL")
        r_in = main.handle_command(main.CommandRequest(text="video call Mom in WhatsApp", session_id="p-wa-2"))
        self.assertEqual(r_in.intent, "WHATSAPP_VIDEO_CALL")
        r_phone = main.handle_command(main.CommandRequest(text="call Mom", session_id="p-ph"))
        self.assertEqual(r_phone.intent, "call_contact")

        # "search python tips on ChatGPT" must NOT be hijacked by RE_WEB_SEARCH
        self.assertIsNone(main.try_fast_parse("search python tips on ChatGPT"))
        # "search weather on Google" MUST stay web_search
        g_fast = main.try_fast_parse("search weather on Google")
        self.assertIsNotNone(g_fast)
        self.assertEqual(g_fast[0], "web_search")

    def test_agent_done_speech_payment_vs_task_done(self) -> None:
        done_json = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Reached checkout",
                "status": "DONE",
                "next_action": None,
                "tts_reply": "",
            }
        )
        req_pay = main.AgentStepRequest(
            session_id="pay-1",
            goal="Book movie ticket",
            step_number=6,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.bt.bms",
                screen_hash="p1",
                nodes=[main.UiNode(id=1, text="Pay Now ₹450 via UPI", clickable=True)],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=done_json):
            r_pay = main.agent_step(req_pay)
        self.assertEqual(r_pay.tts_reply, "Now make the payment")

        req_ok = main.AgentStepRequest(
            session_id="done-1",
            goal="Open Battery settings",
            step_number=3,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.android.settings",
                screen_hash="d1",
                nodes=[main.UiNode(id=1, text="Battery usage", clickable=True)],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=done_json):
            r_ok = main.agent_step(req_ok)
        self.assertEqual(r_ok.tts_reply, "Task done")

    def test_agent_step_accepts_installed_apps_and_native_phone_tools(self) -> None:
        tool_json = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Turning on flashlight next",
                "status": "CONTINUE",
                "next_action": {"type": "TOGGLE_FLASHLIGHT", "text": "on", "wait_ms": 500},
                "tts_reply": "",
            }
        )
        req = main.AgentStepRequest(
            session_id="tool-1",
            goal="Open Blinkit and turn on flashlight",
            installed_apps=["Blinkit", "Uber", "WhatsApp", "Gmail"],
            step_number=1,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.grofers.customerapp",
                screen_hash="t1",
                nodes=[main.UiNode(id=1, text="Search", clickable=True)],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=tool_json) as mock_llm:
            res = main.agent_step(req)
        sent_user_msg = mock_llm.call_args.args[1]
        self.assertIn('"installed_apps"', sent_user_msg)
        self.assertIn("Blinkit", sent_user_msg)
        self.assertEqual(res.next_action.type, "TOGGLE_FLASHLIGHT")
        self.assertEqual(res.next_action.text, "on")

    def test_agent_step_includes_recent_turns_short_term_memory(self) -> None:
        reply_json = json.dumps(
            {
                "previous_step_verified": True,
                "verification_note": "Using memory from previous turn",
                "status": "CONTINUE",
                "next_action": {"type": "TYPE_TEXT", "target_node_id": 0, "text": "India"},
                "tts_reply": "",
            }
        )
        req = main.AgentStepRequest(
            session_id="mem-1",
            goal="type India",
            recent_turns=["User: search India in ChatGPT [open_app] -> Opening ChatGPT"],
            step_number=1,
            current_screen=main.AgentScreenSnapshot(
                package_name="com.openai.chatgpt",
                screen_hash="m1",
                nodes=[main.UiNode(id=0, hint="Message", editable=True)],
            ),
        )
        with patch.object(main, "_invoke_llm", return_value=reply_json) as mock_llm:
            res = main.agent_step(req)
        self.assertIn('"recent_turns"', mock_llm.call_args.args[1])
        self.assertIn("ChatGPT", mock_llm.call_args.args[1])
        self.assertEqual(res.next_action.type, "TYPE_TEXT")


if __name__ == "__main__":
    unittest.main()
