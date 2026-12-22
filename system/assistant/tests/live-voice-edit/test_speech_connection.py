"""Exercise the utterance transport without logging or posting real prompts."""
from unittest import TestCase
from unittest.mock import patch
import time

import cerebras_patch as provider


class ChannelTests(TestCase):
    def setUp(self):
        factory = patch.object(provider.http.client, "HTTPSConnection")
        self.https = factory.start()
        self.addCleanup(factory.stop)
        self.client = self.https.return_value
        self.channel = provider.SpeechConnection()
        self.addCleanup(self.channel.close)
        self.resp = self.client.getresponse.return_value
        self.resp.status = 200
        self.resp.will_close = False
        self.resp.isclosed.return_value = True
        self.resp.read.return_value = b""
        self.resp.__iter__.return_value = [
            b'data: {"choices":[{"delta":{"content":"TSX"},"finish_reason":"stop"}]}',
            b'data: [DONE]',
        ]

    def run_call(self, **kwargs):
        return provider.complete("test-only", {}, deadline=time.monotonic()+2,
                                 channel=self.channel, **kwargs)

    def test_tls_only_then_keep_alive(self):
        self.assertTrue(self.channel.prepare())
        self.client.request.assert_not_called()
        self.client.connect.assert_called_once_with()
        for _ in range(2):
            source, timing = self.run_call()
            self.assertEqual(source, "TSX")
            self.assertTrue(timing["warm_connection"])
            self.assertLessEqual(timing["sent_ns"],timing["headers_ns"])
        self.assertEqual(self.https.call_count, 1)
        self.assertEqual(self.client.request.call_count, 2)
        self.channel.close()
        self.client.close.assert_called_once_with()

    def test_dropped_warmup_no_replay(self):
        self.client.connect.side_effect = TimeoutError()
        self.assertFalse(self.channel.prepare())
        self.client.request.assert_not_called()
        self.client.getresponse.side_effect = provider.http.client.RemoteDisconnected()
        with self.assertRaisesRegex(RuntimeError, "CEREBRAS_STREAM_ERROR"):
            self.run_call()
        self.assertEqual(self.client.request.call_count, 1)
        self.assertIsNone(self.channel._client)

    def test_body_not_drained_or_server_closed(self):
        for closing, tail in [(False, b"extra"), (True,b"")]:
            self.resp.will_close = closing
            self.resp.read.return_value = tail
            self.assertEqual(self.run_call()[0],"TSX")
            self.assertIsNone(self.channel._client)

    def test_cancel_never_pools_the_stream(self):
        def cancel(_):
            raise RuntimeError("cancelled")
        with self.assertRaisesRegex(RuntimeError,"cancelled"):
            self.run_call(on_delta=cancel)
        self.client.close.assert_called_once_with()
        self.assertIsNone(self.channel._client)

    def test_in_flight_handshake_loses_to_close(self):
        self.client.connect.side_effect = self.channel.close
        self.assertFalse(self.channel.prepare())
        self.client.close.assert_called_once_with()
        with self.assertRaisesRegex(RuntimeError, "CLOSED_SPEECH_CONNECTION"):
            self.run_call()
        self.client.request.assert_not_called()
