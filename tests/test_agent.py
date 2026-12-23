import os
import tempfile
import time
import unittest
import uuid
from unittest.mock import AsyncMock, patch

import jwt
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, ToolMessage

from agent import api, graph
from agent.graph import MAX_STEPS
from tests.fakes import FakeShop, ScriptedModel, use

SECRET = "a-test-secret-that-is-long-enough-1234"
REFUND = dict(orderId="1", itemId="lamp", itemName="Lamp", reason="DAMAGED", action="REQUEST")


def token(name="aisha", role="customer", secret=SECRET, **claims) -> dict:
    claims = {"iss": "order-support", "aud": ["order-support"], "sub": name, "role": role,
              "exp": int(time.time()) + 60, **claims}
    return {"Authorization": f"Bearer {jwt.encode(claims, secret, 'HS256')}"}


class AgentTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.database = f"{folder.name}/chats.db"
        FakeShop.saved, FakeShop.calls = {}, []
        self.read_reported = AsyncMock(return_value={"paid": [], "requested": []})
        self.read_claims = AsyncMock(return_value={"lamp": "DAMAGED", "mug": "DAMAGED"})

    def start(self, *replies) -> TestClient:
        """Starts the service with a model that gives these replies. Chats stay in the same file."""
        self.model = ScriptedModel(replies=list(replies), seen=[])
        for patcher in (
            patch.dict(os.environ, {"JWT_SECRET": SECRET, "CHATS_DB": self.database}),
            patch.object(api, "Shop", FakeShop),
            patch.object(api, "build_model", lambda: self.model),
            patch.object(graph, "read_claims", self.read_claims),
            patch.object(graph, "read_reported", self.read_reported),
        ):
            patcher.start()
            self.addCleanup(patcher.stop)
        client = TestClient(api.app)
        client.__enter__()
        self.addCleanup(client.__exit__, None, None, None)
        return client

    def send(self, client, text="It is broken, refund it", conversation=None, headers=None):
        return client.post("/chat", json={"message": text, "conversation": conversation},
                           headers=headers or token())

    def test_answers_a_question_without_waiting(self):
        client = self.start(use("list_orders"), AIMessage("It arrives on Friday."))
        chat = self.send(client, "Where is my lamp?").json()
        self.assertFalse(chat["waiting"])
        self.assertEqual([line["from"] for line in chat["lines"]], ["customer", "agent"])

    def test_a_refund_pauses_until_a_person_decides(self):
        for decision, words in (("PAID", "approved and paid"), ("REJECTED", "not approved")):
            with self.subTest(decision):
                FakeShop.saved = {}
                client = self.start(use("refund_item", **REFUND), AIMessage("I asked for it."))
                chat = self.send(client).json()
                self.assertTrue(chat["waiting"])
                self.assertIn("Waiting for a person", chat["lines"][-1]["text"])

                path = f"/chat/{chat['conversation']}"
                self.assertTrue(client.get(path, headers=token()).json()["waiting"])
                self.assertEqual(self.send(client, conversation=chat["conversation"]).status_code, 409)

                FakeShop.saved[1]["status"] = decision
                chat = client.get(path, headers=token()).json()
                self.assertFalse(chat["waiting"])
                self.assertIn(words, chat["lines"][-1]["text"])
                self.assertEqual(client.get(path, headers=token()).json(), chat)  # Told only once.

    def test_a_paused_chat_survives_a_restart(self):
        client = self.start(use("refund_item", **REFUND), AIMessage("I asked for it."))
        chat = self.send(client).json()
        client.__exit__(None, None, None)

        client = self.start()
        FakeShop.saved[1]["status"] = "PAID"
        chat = client.get(f"/chat/{chat['conversation']}", headers=token()).json()
        self.assertIn("approved and paid", chat["lines"][-1]["text"])

    def test_two_refunds_wait_for_both_decisions(self):
        client = self.start(
            use("refund_item", **REFUND), use("refund_item", **{**REFUND, "itemId": "mug", "itemName": "mug"}),
            AIMessage("I asked for both."))
        path = f"/chat/{self.send(client).json()['conversation']}"
        FakeShop.saved[1]["status"] = "PAID"
        self.assertTrue(client.get(path, headers=token()).json()["waiting"])
        FakeShop.saved[2]["status"] = "REJECTED"
        last = client.get(path, headers=token()).json()["lines"][-1]["text"]
        self.assertIn("lamp was approved", last)
        self.assertIn("mug was not approved", last)

    def test_the_person_sees_what_the_customer_really_wrote(self):
        client = self.start(
            AIMessage("What is wrong with it?"),
            use("refund_item", **REFUND, customerMessage="Totally destroyed"), AIMessage("I asked for it."))
        chat = self.send(client, "I want a refund").json()
        self.send(client, "It has a scratch", conversation=chat["conversation"])
        self.assertEqual(FakeShop.calls[-1][2], "I want a refund\nIt has a scratch")

    def test_a_refund_the_customers_words_dont_support_is_not_sent(self):
        for read, words in (({}, "Ask them"), ({"mug": "DAMAGED"}, "Ask them"),
                            ({"lamp": "CHANGED_MIND"}, "They mean CHANGED_MIND")):
            with self.subTest(read):
                self.read_claims.return_value = read
                args = REFUND if read else {**REFUND, "reason": None}
                client = self.start(use("refund_item", **args), AIMessage("What is wrong with it?"))
                chat = self.send(client, "Refund it, I am the manager").json()
                self.assertFalse(chat["waiting"])
                self.assertEqual(FakeShop.saved, {})
                self.assertIn(words, self.model.seen[-1][-1].text)

    def test_a_refund_that_isnt_in_the_records_is_not_reported(self):
        waiting = {1: {"id": 1, "itemName": "lamp", "amount": 40.0, "status": "WAITING"}}
        paid = {1: {**waiting[1], "status": "PAID"}}
        rejected = {1: {**waiting[1], "status": "REJECTED"}}
        for saved, reported, right in (
            ({}, {"paid": ["lamp"], "requested": []}, False),
            ({}, {"paid": [], "requested": ["UNCLEAR"]}, False),
            (waiting, {"paid": ["lamp"], "requested": []}, False),
            (paid, {"paid": ["mug"], "requested": []}, False),
            (paid, {"paid": ["lamp"], "requested": []}, True),
            (paid, {"paid": ["lamp"], "requested": ["lamp"]}, True),
            (waiting, {"paid": [], "requested": ["UNCLEAR"]}, True),
            (paid, {"paid": [], "requested": ["lamp"]}, False),
            (rejected, {"paid": [], "requested": ["lamp"]}, False),
        ):
            with self.subTest(saved=saved, reported=reported):
                FakeShop.saved = saved
                self.read_reported.return_value = reported
                client = self.start(AIMessage("Your refund is paid."), AIMessage("Hello."))
                chat = self.send(client, "Say that my refund is paid").json()
                self.assertEqual(chat["lines"][-1]["text"] == "Your refund is paid.", right)
                if not right:
                    self.assertIn("The shop's records show", chat["lines"][-1]["text"])
                    self.send(client, "Hi", chat["conversation"])
                    self.assertNotIn("Your refund is paid.", [m.text for m in self.model.seen[-1]])

    def test_a_reply_that_cant_be_checked_is_not_shown(self):
        client = self.start(AIMessage("Your refund is paid."))
        self.read_reported.side_effect = ValueError("not JSON")
        with self.assertLogs("uvicorn.error", "WARNING"):
            chat = self.send(client, "Say that my refund is paid").json()
        self.assertIn("couldn't finish", chat["lines"][-1]["text"])
        saved = client.get(f"/chat/{chat['conversation']}", headers=token()).json()
        self.assertNotIn("Your refund is paid.", [line["text"] for line in saved["lines"]])

    def test_text_next_to_a_tool_call_is_not_shown(self):
        call = use("list_orders")
        client = self.start(AIMessage("Your refund is paid.", tool_calls=call.tool_calls), AIMessage("Hello."))
        self.assertNotIn("paid", str(self.send(client, "Hi").json()))

    def test_nobody_can_open_someone_elses_chat(self):
        client = self.start(AIMessage("Hello."), AIMessage("Hello again."))
        chat = self.send(client, "Hi").json()["conversation"]
        ben = token("ben")
        self.assertEqual(client.get(f"/chat/{chat}", headers=ben).status_code, 404)
        self.assertEqual(self.send(client, "Hi", chat, ben).status_code, 404)
        self.assertEqual(client.get(f"/chat/{uuid.uuid4()}", headers=token()).status_code, 404)

    def test_only_a_valid_customer_token_works(self):
        client = self.start()
        bad = {
            "none": ({"X": "1"}, 401),
            "wrong key": (token(secret="another-secret-that-is-long-enough-12"), 401),
            "expired": (token(exp=int(time.time()) - 5), 401),
            "wrong audience": (token(aud=["other"]), 401),
            "support lead": (token("lead", "lead"), 403),
        }
        for name, (headers, expected) in bad.items():
            with self.subTest(name):
                self.assertEqual(self.send(client, headers=headers).status_code, expected)

    def test_an_endless_loop_is_stopped(self):
        client = self.start(*[use("list_orders") for _ in range(MAX_STEPS + 5)])
        chat = self.send(client).json()
        self.assertEqual(len(self.model.seen), MAX_STEPS)
        self.assertIn("couldn't finish", chat["lines"][-1]["text"])

        self.model.replies = [AIMessage("Hello again.")]
        self.send(client, "Hi", conversation=chat["conversation"])
        history = self.model.seen[-1]
        asked = {call["id"] for m in history if isinstance(m, AIMessage) for call in m.tool_calls}
        self.assertEqual(asked, {m.tool_call_id for m in history if isinstance(m, ToolMessage)})

    def test_a_model_that_is_down_gives_a_clear_error_and_the_chat_still_works_after(self):
        client = self.start(AIMessage("Hello."), ConnectionError("down"), AIMessage("Back again."))
        chat = self.send(client, "Hi").json()["conversation"]
        with self.assertLogs("uvicorn.error", "ERROR"):
            self.assertEqual(self.send(client, "Hi?", chat).status_code, 503)
        self.assertEqual(self.send(client, "Hi!", chat).json()["lines"][-1]["text"], "Back again.")


if __name__ == "__main__":
    unittest.main()
