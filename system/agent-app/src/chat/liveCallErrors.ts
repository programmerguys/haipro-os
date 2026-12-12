/**
 * Owner-facing reasons for a Live call that failed or dropped. The Audio Engine reports a stable code (and, for
 * provider failures, the provider's own words as `errorDetail`: WebSocket close code/reason, HTTP status or network
 * cause); the call screen shows both instead of a bare "Connection failed".
 */
/** Why a Live call ended, by the engine's stable code: [English, 中文]. Unknown codes fall back to the code itself. */
export const CALL_ERRORS: Record<string, [string, string]> = {
  PROVIDER_NOT_CONFIGURED: ['No API key is saved for this voice engine. Add it in Audio settings.', '这个通话引擎还没有保存 API Key，请到语音与音频设置里添加。'],
  PROVIDER_AUTH_FAILED: ['The provider refused the API key. Check or replace it in Audio settings.', '服务商拒绝了 API Key，请到语音与音频设置里检查或更换。'],
  PROVIDER_QUOTA_EXCEEDED: ['The API key is out of quota or rate-limited. Try again later or use another key.', 'API Key 额度用尽或被限流，请稍后再试或更换 Key。'],
  PROVIDER_MODEL_UNAVAILABLE: ['This key cannot use the Gemini Live model.', '这个 Key 无法使用 Gemini Live 模型。'],
  PROVIDER_REGION_UNSUPPORTED: ['Gemini Live is not available from this network location. Check the proxy region.', '当前网络出口地区不支持 Gemini Live，请检查代理节点地区。'],
  PROVIDER_REJECTED: ['The provider rejected the session.', '服务商拒绝了本次会话。'],
  PROVIDER_PROTOCOL_ERROR: ['The provider sent a message Taku does not understand.', '服务商返回了 Taku 无法识别的消息。'],
  PROVIDER_UNAVAILABLE: ['The provider is temporarily unavailable. Try again.', '服务商暂时不可用，请重试。'],
  PROVIDER_DISCONNECTED: ['The provider closed the connection.', '服务商关闭了连接。'],
  NETWORK_UNREACHABLE: ['Cannot reach Google. Check the phone network and proxy.', '无法连接到 Google，请检查手机网络和代理。'],
  NETWORK_TLS_FAILED: ['The secure connection failed; a proxy may be intercepting it.', '安全连接失败，可能被代理拦截。'],
  NETWORK_TIMEOUT: ['The connection timed out. Check the network and proxy.', '连接超时，请检查网络和代理。'],
  NETWORK_FAILED: ['The network connection dropped.', '网络连接中断。'],
  CONNECT_TIMEOUT: ['The voice engine did not become ready in time.', '通话引擎未能及时就绪。'],
  CONFIG_UNAVAILABLE: ["Taku's configuration service did not answer.", 'Taku 配置服务没有响应。'],
  POLICY_REVOKED: ['Voice AI is paused in system settings.', '系统设置里已暂停语音 AI。'],
  QUEUE_BACKLOG: ['The upload fell behind; the network is too slow.', '上传积压，网络太慢。'],
  ENGINE_UNAVAILABLE: ['The audio engine is unavailable.', '音频引擎不可用。'],
  RESOURCE_BUSY: ['Another call is using the microphone.', '另一个通话正在占用麦克风。'],
  AUDIO_FOCUS_LOST: ['Another app took the audio.', '其他应用占用了音频。'],
  CAPTURE_SILENCED: ['The system silenced the microphone.', '系统静音了麦克风。'],
  CAPTURE_FAILED: ['The microphone stopped working.', '麦克风无法工作。'],
  AEC_UNAVAILABLE: ['Echo cancellation is unavailable on this device.', '这台设备无法开启回声消除。'],
  AUDIO_ROUTE_CHANGED: ['The audio output changed during the call.', '通话中音频输出设备发生了变化。'],
};

/** The owner-facing reason for a failed or dropped call, plus the provider's own words when they add something. */
export function callErrorText(code: string | null | undefined, detail: string | null | undefined, language: 'zh' | 'en'): {message: string; detail: string | null} | null {
  if (!code) return null;
  const known = CALL_ERRORS[code];
  const message = known ? known[language === 'zh' ? 1 : 0] : code;
  const extra = detail?.trim().slice(0, 300) || null;
  return {message, detail: extra && extra !== message ? (known ? `${extra} · ${code}` : extra) : (known ? code : null)};
}
