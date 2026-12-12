// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Compares only what the two complete inputs can prove. No semantic equivalence from excerpts. */
final class LiveCapabilityComparison {
    private LiveCapabilityComparison() {}

    static JSONObject partial(String reason) throws Exception {
        return new JSONObject().put("decision","partial").put("reason",reason).put("summary","缺少完整结果")
                .put("evidence",new JSONArray());
    }

    private static String excerpt(String value) {
        return value.codePointCount(0,value.length())<=100 ? value : value.substring(0,value.offsetByCodePoints(0,99))+"…";
    }

    /** A common explicit claims format. Unknown/missing units and scopes are never silently guessed. */
    private static Map<String,JSONObject> claims(String source) {
        Map<String,JSONObject> out=new TreeMap<>();
        try {
            org.json.JSONTokener reader = new org.json.JSONTokener(source);
            Object value = reader.nextValue();
            if (!(value instanceof JSONObject) || reader.nextClean()!=0 || source.indexOf(0)>=0) return null;
            JSONObject payload=(JSONObject)value;
            JSONArray rows=payload.getJSONArray("claims");
            if(rows.length()==0 || rows.length()>32 || payload.length()!=1) return null;
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                if(row.length()!=4) return null;
                for(String k:List.of("key","scope","unit"))
                    if(!(row.get(k) instanceof String) || row.getString(k).trim().isEmpty() || row.getString(k).length()>80) return null;
                Object v=row.get("value");
                if(!(v instanceof String || v instanceof Boolean || v instanceof Number) || v.toString().trim().isEmpty()) return null;
                String key=row.getString("key");
                if(out.put(key,row)!=null) return null;
            }
            return out;
        } catch(Exception malformed){return null;}
    }

    static JSONObject compare(String left, String right) throws Exception {
        if(left.trim().isEmpty() || right.trim().isEmpty()) return partial("RESULT_INCOMPLETE");
        JSONObject out=new JSONObject().put("coverage","full").put("leftDigest",EvolveObjects.sha256(left))
                .put("rightDigest",EvolveObjects.sha256(right));
        JSONArray evidence=new JSONArray();
        boolean mismatch=false, uncertain=false;
        Map<String,JSONObject> a=claims(left),b=claims(right);
        if(a!=null && b!=null){
            TreeSet<String> keys=new TreeSet<>(a.keySet());
            keys.addAll(b.keySet());
            for(String key:keys){
                JSONObject x=a.get(key),y=b.get(key);
                if(x==null || y==null || !x.get("unit").equals(y.get("unit")) || !x.get("scope").equals(y.get("scope"))){
                    uncertain=true;
                    continue;
                }
                String oldValue=EvolveObjects.canonical(x.get("value")), newValue=EvolveObjects.canonical(y.get("value"));
                boolean equal=oldValue.equals(newValue);
                mismatch |= !equal;
                evidence.put(new JSONObject().put("key",excerpt(key+" · "+x.getString("scope")+" · "+x.getString("unit")))
                        .put("left",excerpt(oldValue)).put("right",excerpt(newValue)).put("equal",equal));
            }
            out.put("basis","claims");
        } else {
            // Fallback reports a literal text comparison, never an inferred semantic conclusion.
            out.put("basis","exact_text");
            if(!left.equals(right)){
                int n=0;
                while(n<Math.min(left.length(),right.length()) && left.charAt(n)==right.charAt(n))n++;
                if(n>0 && Character.isHighSurrogate(left.charAt(n-1)))n--;
                int start=Math.max(0,n-25);
                if(start>0 && Character.isLowSurrogate(left.charAt(start)))start--;
                evidence.put(new JSONObject().put("key","原文差异 · "+n).put("offsetUtf16",n)
                        .put("left",excerpt(left.substring(start))).put("right",excerpt(right.substring(start))).put("equal",false));
                uncertain=true;
            }
        }
        if(evidence.toString().getBytes(StandardCharsets.UTF_8).length>8192)return partial("EVIDENCE_TOO_LARGE");
        if(uncertain)out.put("reason",a!=null&&b!=null?"INCOMPATIBLE_SCOPE":"TEXT_REVIEW_REQUIRED");
        String decision=uncertain?"inconclusive":mismatch?"different":"equal";
        String summary=uncertain?"需要核对原文":mismatch?"有明确差异":a!=null?"本次比较项一致":"两份原文相同";
        return out.put("decision",decision).put("summary",summary).put("evidence",evidence);
    }
}
