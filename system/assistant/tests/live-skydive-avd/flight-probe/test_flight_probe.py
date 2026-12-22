"""Offline socket and control-flow tests. Never use a real device."""
import socket
import struct
import unittest
from unittest.mock import patch

import flight_probe as probe


def xml(pkg=probe.JOURNEY):
    return (f'<hierarchy><node text="演示行程" package="{pkg}" bounds="[0,12][200,80]" '
            'password="false" editable="false" clickable="true" enabled="true"/></hierarchy>').encode()


def reply(sock, data):
    sock.sendall(struct.pack(">i",len(data))+data)


class Client(unittest.TestCase):
    def setUp(self):
        self.sock, self.server=socket.socketpair()
        self.server.settimeout(1.5)
        self.agent=probe.Probe(self.sock)
        self.addCleanup(self.server.close)
        self.addCleanup(self.agent.close)

    def test_persistent(self):
        reply(self.server,xml())
        self.assertEqual(self.agent.tree(probe.JOURNEY).find("node").get("text"),"演示行程")
        self.assertEqual(self.server.recv(1),b"\x01")
        self.server.sendall(struct.pack(">i",-2))
        with self.assertRaisesRegex(probe.ProbeError,"WRONG_APP"):
            self.agent.tree(probe.HOME)
        self.assertEqual(self.server.recv(1),b"\x02")
        reply(self.server,xml(probe.HOME))
        self.assertEqual(self.agent.tree(probe.HOME).find("node").get("package"),probe.HOME)
        self.assertEqual(self.server.recv(1),b"\x02")
        self.agent.close()
        self.assertEqual(self.server.recv(1),b"\x00")
        with self.assertRaisesRegex(probe.ProbeError,"CLOSED"):
            self.agent.tree(probe.HOME)

    def test_reject_unauthorized(self):
        with self.assertRaisesRegex(probe.ProbeError,"INVALID_PACKAGE"):
            self.agent.tree("org.example")
        self.server.settimeout(.05)
        with self.assertRaises(socket.timeout):
            self.server.recv(1)

    def test_hidden(self):
        for data in [xml("org.example"),xml().replace(b'password="false"',b'password="true"'),
                     xml().replace(b'editable="false"',b'editable="true"'),
                     b'<!DOCTYPE bad><hierarchy/>', b'<broken>']:
            with self.assertRaises(probe.ProbeError):
                probe._parse(data,probe.JOURNEY)

    def test_bad_length_closes(self):
        self.server.sendall(struct.pack(">i",196609))
        with self.assertRaisesRegex(probe.ProbeError,"INVALID_LENGTH"):
            self.agent.tree(probe.JOURNEY)
        self.assertIsNone(self.agent.sock)

    def test_midstream_disconnect(self):
        self.server.sendall(struct.pack(">i",50)+b"<hierarchy>")
        self.server.shutdown(socket.SHUT_WR)
        with self.assertRaisesRegex(probe.ProbeError,"PROBE_IO"):
            self.agent.tree(probe.JOURNEY)
        self.assertIsNone(self.agent.sock)

    def test_deadline(self):
        with self.assertRaises(TimeoutError):
            probe._read(self.sock,4,0)

    def test_wrong_target_never_forwards(self):
        with patch.object(probe,"_adb",return_value="wrong\nOK") as cmd:
            with self.assertRaisesRegex(probe.ProbeError,"WRONG_AVD"):
                with probe.connected(): self.fail("guard missed")
            cmd.assert_called_once_with("emu","avd","name")

    def test_cleanup_after_error(self):
        calls=[]
        def adb(*args):
            calls.append(args)
            return "48902"
        with patch.object(probe,"_guard"),patch.object(probe,"_adb",side_effect=adb), \
             patch.object(probe.subprocess,"Popen") as popen, \
             patch.object(probe,"_connect",return_value=self.agent):
            with self.assertRaisesRegex(RuntimeError,"interrupted"):
                with probe.connected() as reader:
                    self.assertIs(reader,self.agent)
                    raise RuntimeError("interrupted")
            self.assertEqual(len(calls),2)
            self.assertTrue(calls[0][2].startswith("localabstract:flightprobe"))
            self.assertEqual(calls[-1],("forward","--remove","tcp:48902"))
            self.assertIsNone(self.agent.sock)
            self.assertEqual(popen.call_count,1)
            self.assertIn("instrument",popen.call_args.args[0])


if __name__=="__main__":
    unittest.main()
