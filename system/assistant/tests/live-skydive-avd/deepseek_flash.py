"""OpenAI-compatible DeepSeek Flash transport. The caller owns credentials."""
from http.client import HTTPConnection, HTTPSConnection
import cerebras_patch as streaming


class Flash:
    def __init__(self, *, tunnel_port=None):
        # Only a deliberate local tunnel may use plain loopback HTTP.
        self.tunnel_port = tunnel_port
        self.MODEL = 'deepseek/deepseek-flash' if tunnel_port else 'deepseek-flash'

    def SpeechConnection(self):
        def dial(timeout):
            if self.tunnel_port:
                return HTTPConnection('127.0.0.1', self.tunnel_port, timeout=timeout)
            return HTTPSConnection('api.deepseek.com', timeout=timeout)
        return streaming.SpeechConnection(dial)

    @staticmethod
    def chat_options(budget):
        return dict(thinking={'type':'disabled'}, temperature=.12, max_tokens=budget)

    def complete(self,key,body,*,channel,**options):
        if not channel or body.get('model') != self.MODEL:
            raise ValueError('Unexpected Flash transport')
        try:
            text,metrics = streaming.complete(key, body, channel=channel, **options)
        except RuntimeError as error:
            raise RuntimeError(str(error).replace('CEREBRAS_', 'FLASH_')) from None
        name = metrics.get('reported_model')
        if name and 'flash' not in name.lower():
            raise RuntimeError('Unexpected provider response model')
        return text,metrics
