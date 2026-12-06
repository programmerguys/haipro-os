package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure rules for the one model runtime: the Broker runs {@code agy acp} (Google's Antigravity CLI)
 * itself, with the user's Gemini subscription and a private sign-in profile. Only a root-owned system
 * copy or the dedicated root-only development install is ever started, its HOME is Taku's private
 * profile, and it receives a fixed environment ({@link AgyAcpRuntime#environment}).
 */
final class AgyAcpPolicy {
 private AgyAcpPolicy(){}

 static final String NAME="Gemini (Antigravity)";
 /** The model new installs start with; the user picks another from the agent's catalog. */
 static final String DEFAULT_MODEL="gemini-4-neon";
 /** Where an image ships agy, preferred when present. */
 static final String SYSTEM_BINARY="/system_ext/bin/agy";
 /** The dedicated, root-only agy directory used by development installs. */
 static final String DATA_BINARY="/data/local/agentos/acp/bin/agy";
 static final List<String> SIGN_IN_HOSTS=Arrays.asList("accounts.google.com");
 static final int MAX_CODE=4096;

 /** The connection mode of the main assistant: {@code agy acp}, driven directly. */
 static final String DIRECT_MODE="agy_acp";
 /** agy's HOME: a private profile; its Google sign-in lives in {@code <home>/.gemini}. */
 static final String DIRECT_HOME="/data/local/agentos/acp/home";
 /** The working directory every ACP session is opened in. */
 static final String DIRECT_CWD="/data/local/agentos/work";

 /**
  * The only executables Taku starts as {@code agy}: the image's copy or the root-only development
  * install. Anything else (PATH lookups, shell-writable locations, symlink tricks) is refused.
  */
 static boolean trustedBinary(String path){return SYSTEM_BINARY.equals(path)||DATA_BINARY.equals(path);}

 static boolean validModel(String model){return model!=null&&model.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");}

 private static final Pattern URL=Pattern.compile("https://[^\\s\"'<>`]+");
 /** The first Google sign-in link in a line agy printed, or null. Nothing else in the line is kept. */
 static String signInUrl(String line){
  Matcher m=URL.matcher(line);
  while(m.find()){
   String url=m.group().replaceAll("[).,;:\\]]+$","");
   int slash=url.indexOf('/',8);String host=(slash<0?url.substring(8):url.substring(8,slash)).toLowerCase(java.util.Locale.ROOT);
   int q=host.indexOf('?');if(q>=0)host=host.substring(0,q);
   if(SIGN_IN_HOSTS.contains(host))return url;
  }
  return null;
 }

 /** What agy takes back on its stdin: the code Google's page shows, or the URL the browser landed on. */
 static String code(String raw)throws IOException{
  String code=raw==null?"":raw.trim();
  if(code.isEmpty())throw new IOException("SECRET_EMPTY");
  if(code.length()>MAX_CODE)throw new IOException("INVALID_CREDENTIAL");
  for(int i=0;i<code.length();i++){char c=code.charAt(i);if(Character.isWhitespace(c)||Character.isISOControl(c))throw new IOException("INVALID_CREDENTIAL");}
  return code;
 }

 static String clip(String value,int max){String clean=value.replaceAll("\\p{Cntrl}"," ").trim();return clean.length()>max?clean.substring(0,max):clean;}
}
