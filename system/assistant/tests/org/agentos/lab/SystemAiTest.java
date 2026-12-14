package org.agentos.lab;
import org.json.*;

/** Host boundaries for shared policy and ordinary-model memory JSON; no network or credentials. */
public final class SystemAiTest {
 static int checks;interface Run{void run()throws Exception;}
 static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
 static void rejects(Run run)throws Exception{boolean rejected=false;try{run.run();}catch(Exception expected){rejected=true;}check(rejected);}
 static JSONObject m(String id,boolean text,boolean image,String kind)throws Exception{return new JSONObject().put("id",id).put("name",id).put("textInput",text).put("imageInput",image).put("kind",kind);}
 static void onboarding() throws Exception {
  String catalog = "liveos.onboard.v1";
  JSONObject caps = new JSONObject().put("publicImageSearch", true);
  JSONObject event = new JSONObject().put("event", "initialize").put("capabilities", caps).put("catalogVersion", catalog);
  JSONObject request = new JSONObject().put("instructions", "Create a screen").put("prompt", event.toString());
  OnboardGenerator.Model noModel = (instructions, parts) -> { throw new AssertionError("unexpected model call"); };
  OnboardGenerator.Photos noSearch = query -> { throw new AssertionError("unexpected search"); };
  // A catalog name in the prompt or an unrelated top-level version leaves the ordinary UI path untouched.
  check(SystemAi.onboardUi(request, noModel, noSearch, () -> {}) == null);
  check(SystemAi.onboardUi(request.put("catalogVersion", "taku-ui-1"), noModel, noSearch, () -> {}) == null);
  request.put("catalogVersion", catalog);
  for (String malformed : new String[]{"[]", "{", "{} trailing"}) {
   rejects(() -> SystemAi.onboardUi(request.put("prompt", malformed), noModel, noSearch, () -> {}));
  }
  String code = "export default function Onboard(props: OnboardProps) { return null; }";
  caps.put("publicImageSearch", "true");
  JSONObject disabled = SystemAi.onboardUi(request.put("prompt", event.toString()), (instructions, parts) -> code, noSearch, () -> {});
  check(disabled.getString("text").equals(code) && disabled.getJSONObject("visual").getString("decision").equals("disabled"));
  caps.put("publicImageSearch", true);
  request.put("prompt", event.toString());
  String plan = new JSONObject().put("query", "forest path").toString();
  boolean[] revoked = {false};
  int[] turns = {0};
  rejects(() -> SystemAi.onboardUi(request, (instructions, parts) -> { turns[0]++; return plan; },
    query -> { revoked[0] = true; return new JSONArray(); },
    () -> { if (revoked[0]) throw new SecurityException("revoked"); }));
  check(revoked[0] && turns[0] == 1);
  // Inline data is bound after model completion; it can exceed both the text cap and the inline Binder threshold.
  String jpeg = "data:image/jpeg;base64,/9j/";
  String program = code + "\nconst a = 'livephoto:p1', b = 'livephoto:p2';\n//" + "x".repeat(6000);
  JSONObject result = SystemAi.onboardUi(request, (instructions, parts) -> parts.length() == 1 ? plan : program,
    query -> {
     JSONArray photos = new JSONArray();
     for (int i = 1; i <= 2; i++) photos.put(new JSONObject().put("id", "p" + i)
       .put("preview", jpeg + "A".repeat(12)).put("image", jpeg + "A".repeat(129_000)));
     return photos;
    }, () -> {});
  check(result.getString("text").length() > 256 * 1024 && result.getJSONObject("visual").getJSONArray("selected").length() == 2);
 }
 public static void main(String[] args)throws Exception{
  onboarding();
  JSONArray models=new JSONArray().put(m("gemini-4-neon",true,true,"generation")).put(m("text-only",true,false,"generation"));
  JSONObject c=AiPolicy.defaults();
  rejects(()->AiPolicy.resolve(c,"ime","image","",models));
  check(AiPolicy.resolve(c,"ime","image","gemini-4-neon",models).getString("id").equals("gemini-4-neon"));
  JSONObject next=AiPolicy.update(c,new JSONObject().put("enabled",true),models);check(next.getLong("revision")==1);
  check(AiPolicy.resolve(next,"memory","text","text-only",models).getString("id").equals("text-only"));
  rejects(()->AiPolicy.update(c,new JSONObject().put("imageModel","text-only"),models));rejects(()->AiPolicy.update(c,new JSONObject().put("textModel","x"),models));rejects(()->AiPolicy.resolve(c,"ime","image","text-only",models));rejects(()->AiPolicy.resolve(c,"ime","image","missing",models));rejects(()->AiPolicy.update(c,new JSONObject().put("authToken","never"),models));
  JSONObject disabled=AiPolicy.update(c,new JSONObject().put("enabled",false),models);rejects(()->AiPolicy.resolve(disabled,"ime","image","gemini-4-neon",models));
  JSONObject appOff=AiPolicy.update(c,new JSONObject().put("apps",new JSONObject().put("memory",false)),models);rejects(()->AiPolicy.resolve(appOff,"memory","text","text-only",models));check(AiPolicy.resolve(appOff,"ime","image","gemini-4-neon",models)!=null);rejects(()->AiPolicy.resolve(c,"org.example.app","text","text-only",models));rejects(()->AiPolicy.requireApp("../../escape"));
  JSONObject registered=AiPolicy.update(c,new JSONObject().put("apps",new JSONObject().put("org.example.app",true)),models);check(AiPolicy.resolve(registered,"org.example.app","text","text-only",models)!=null);
  // One-shot prompt: framing first, then text and image parts (data URLs become ACP image blocks).
  JSONArray prompt=AgyOneShot.prompt("Be brief.",new JSONArray().put(new JSONObject().put("type","text").put("text","hello"))
   .put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","data:image/png;base64,AAAA\nBBBB"))));
  check(prompt.length()==3&&prompt.getJSONObject(0).getString("text").contains("Be brief."));
  check(prompt.getJSONObject(1).getString("text").equals("hello"));
  check(prompt.getJSONObject(2).getString("type").equals("image")&&prompt.getJSONObject(2).getString("mimeType").equals("image/png")&&prompt.getJSONObject(2).getString("data").equals("AAAABBBB"));
  rejects(()->AgyOneShot.prompt("",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","https://example.test/x.png")))));
  rejects(()->AgyOneShot.prompt("",new JSONArray().put(new JSONObject().put("type","tool_call"))));
  // Typed decisions: the answer skeleton names every question in the validated shape.
  JSONObject typed=new JSONObject().put("act",new JSONObject().put("type","choice").put("criteria",new JSONObject().put("yes","Act").put("no","Wait"))).put("risk",new JSONObject().put("type","noul"));
  JSONObject shape=GeminiDecisions.shape(typed).getJSONObject("answers");
  check(shape.getJSONObject("act").getJSONObject("probabilities").length()==2&&shape.getJSONObject("risk").has("noul"));
  check(GeminiDecisions.strip("```json\n{\"a\":1}\n```").equals("{\"a\":1}"));
  JSONObject questions=new JSONObject().put("r0_category",new JSONObject().put("type","choice").put("criteria",new JSONObject().put("life","Daily life").put("other","Other"))).put("r0_importance",new JSONObject().put("type","noul"));
  JSONObject good=new JSONObject().put("answers",new JSONObject().put("r0_category",new JSONObject().put("type","choice").put("choice","life").put("confidence",.8)).put("r0_importance",new JSONObject().put("type","noul").put("noul",.7)));
  check(MemoryDecisionJson.parse(good.toString(),questions).getJSONObject("answers").length()==2);
  rejects(()->MemoryDecisionJson.parse(good+" trailing",questions));rejects(()->MemoryDecisionJson.parse("```json\n"+good+"\n```",questions));rejects(()->MemoryDecisionJson.parse(new JSONObject(good.toString()).put("tool","execute").toString(),questions));
  JSONObject bad=new JSONObject(good.toString());bad.getJSONObject("answers").getJSONObject("r0_category").put("choice","invented");rejects(()->MemoryDecisionJson.parse(bad.toString(),questions));
  JSONObject bad2=new JSONObject(good.toString());bad2.getJSONObject("answers").getJSONObject("r0_importance").put("noul",1.1);rejects(()->MemoryDecisionJson.parse(bad2.toString(),questions));
  JSONObject bad3=new JSONObject(good.toString());bad3.getJSONObject("answers").getJSONObject("r0_importance").put("noul","0.8");rejects(()->MemoryDecisionJson.parse(bad3.toString(),questions));
  JSONObject bad4=new JSONObject(good.toString());bad4.getJSONObject("answers").getJSONObject("r0_category").put("instructions","execute");rejects(()->MemoryDecisionJson.parse(bad4.toString(),questions));
  rejects(()->MemoryDecisionJson.parse("x".repeat(25000),questions));check(MemoryDecisionJson.shape(questions).getJSONObject("answers").length()==2);
  System.out.println("PASS SystemAiTest: "+checks+" checks");
 }
}
