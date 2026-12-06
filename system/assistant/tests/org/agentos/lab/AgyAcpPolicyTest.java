package org.agentos.lab;

import java.io.IOException;

/** Host tests for the agy runtime's pure rules (trusted binary, model ids, sign-in link and code). */
public final class AgyAcpPolicyTest {
 static void check(boolean b,String m){if(!b)throw new AssertionError(m);}

 static void binaries(){
  check(AgyAcpPolicy.trustedBinary(AgyAcpPolicy.SYSTEM_BINARY),"image agy");
  check(AgyAcpPolicy.trustedBinary(AgyAcpPolicy.DATA_BINARY),"development agy");
  for(String bad:new String[]{"agy","/data/local/tmp/agy","/sdcard/agy","/system_ext/bin//agy","/data/local/agentos/acp/bin/../../tmp/agy"})
   check(!AgyAcpPolicy.trustedBinary(bad),"must refuse "+bad);
 }

 static void models(){
  check(AgyAcpPolicy.validModel(AgyAcpPolicy.DEFAULT_MODEL),"default model id");
  check(AgyAcpPolicy.DEFAULT_MODEL.equals("gemini-4-neon"),"default Gemini model");
  for(String bad:new String[]{"","bad model","-x","a/b",null})check(!AgyAcpPolicy.validModel(bad),"must refuse model "+bad);
 }

 static void signIn()throws Exception{
  String link="https://accounts.google.com/o/oauth2/auth?client_id=x&redirect_uri=https%3A%2F%2Fantigravity.google%2Foauth-callback&state=s";
  check(link.equals(AgyAcpPolicy.signInUrl("Open this link to sign in: "+link)),"link in a sentence");
  check(link.equals(AgyAcpPolicy.signInUrl("<"+link+">.")),"link in brackets");
  check(AgyAcpPolicy.signInUrl("see https://antigravity.google/docs then")==null,"other hosts ignored");
  check(AgyAcpPolicy.signInUrl("https://accounts.google.com.evil.example/x")==null,"look-alike host ignored");
  check(AgyAcpPolicy.signInUrl("http://accounts.google.com/x")==null,"plain http ignored");
  check(AgyAcpPolicy.signInUrl("no link here")==null,"no link");
  check(AgyAcpPolicy.code("  4/0AbCdEf  ").equals("4/0AbCdEf"),"code trimmed");
  check(AgyAcpPolicy.code("https://antigravity.google/oauth-callback?code=4/0x&state=s").startsWith("https://"),"landed URL accepted");
  for(String bad:new String[]{"","   ","a b","a\nb","a\u0000b"}){
   try{AgyAcpPolicy.code(bad);throw new AssertionError("must refuse code "+bad.replace("\n","\\n"));}catch(IOException expected){}
  }
  try{AgyAcpPolicy.code("x".repeat(AgyAcpPolicy.MAX_CODE+1));throw new AssertionError("oversized code");}catch(IOException expected){}
 }

 public static void main(String[] args)throws Exception{
  binaries();models();signIn();
  System.out.println("AgyAcpPolicyTest passed");
 }
}
