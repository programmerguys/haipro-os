"""Offline checks for explicit provider routing and exactly one generation."""
from pathlib import Path
import sys,unittest
from tempfile import TemporaryDirectory
from unittest.mock import patch
here=Path(__file__).resolve().parent
with patch.object(sys,'path',[str(here),str(here.parent/'live-voice-edit'),str(here.parent/'live-onboard-avd'),*sys.path]):
    import float_runtime as live
    from deepseek_flash import Flash

class FloatModelTests(unittest.TestCase):
    def test_rejected_draft_does_not_start_repair_under_single_call(self):
        report={};received=[]
        class Provider:
            MODEL='deepseek-flash'
            chat_options=staticmethod(Flash.chat_options)
            def complete(self,key,request,**kwargs):
                received.append(request)
                return 'export function usePage(){return {}}\n\n<View/>',{'reported_model':self.MODEL}
        with TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(RuntimeError,'FIRST_PASS_REJECTED'):
                live.generate('test',{},lambda v:(None,None,'bad output'),None,None,
                              Path(tmp),report,current=lambda:True,live=lambda:None,
                              provider=Provider(),one_shot=True)
        self.assertEqual(len(received),1)
        self.assertEqual(received[0]['model'],'deepseek-flash')
        self.assertEqual(received[0]['thinking'],{'type':'disabled'})
        self.assertNotIn('reasoning_format',received[0])
        self.assertEqual(report['calls'][0]['reported_model'],'deepseek-flash')
        self.assertEqual(len(report['calls']),1)

    def test_route_and_response_names_checked(self):
        import deepseek_flash
        direct=Flash()
        routed=Flash(tunnel_port=13445)
        self.assertEqual(routed.MODEL,'deepseek/deepseek-flash')
        with self.assertRaises(ValueError):
            direct.complete(None,{'model':routed.MODEL},channel=object())
        with patch.object(deepseek_flash.streaming,'complete',return_value=('x',{'reported_model':'unexpected-model'})):
            with self.assertRaisesRegex(RuntimeError,'Unexpected provider'):
                direct.complete(None,{'model':direct.MODEL},channel=object())
