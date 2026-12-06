package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.net.ssl.*;

/** WorkBuddy OAuth contract aligned with community 0.2.54; never retry an ambiguous refresh POST. */
final class WorkBuddyAuth {
    static final String CLIENT_VERSION = "5.9.3";
    static final String USER_AGENT = "WorkBuddy/" + CLIENT_VERSION;
    static final long EARLY_MS = 60_000L;
    static final long LEAD_MS = 5 * 60_000L;
    static final long AHEAD_MS = 10L * 86_400_000L;
    static final long LONG_MS = 2L * AHEAD_MS;
    static final long AGED_MS = 86_400_000L;
    /** 按账号稳定分散提前续期的抖动窗口（4 小时），避免同批登录账号在同一分钟扎堆刷新。 */
    static final long AHEAD_JITTER_MAX_MS = 4L * 3_600_000L;
    static final long AHEAD_RETRY_MS = 60_000L;
    static final long AHEAD_RETRY_MOST = 30 * 60_000L;
    static final String[] ROTATING_FIELDS={"access","token","refresh","expires","refreshExpiresAt","domain","tokenType"};
    private static final String CRLF=new String(new char[]{13,10});
    static final class Failure extends IOException {
        final boolean notSent;
        final int status;
        final int code;
        final boolean refreshRefused;
        Failure(String kind,boolean notSent,int status){this(kind,notSent,status,0,status==401);}
        Failure(String kind,boolean notSent,int status,int code,boolean refreshRefused){
            super("WorkBuddy "+kind);
            this.notSent=notSent;
            this.status=status;
            this.code=code;
            this.refreshRefused=refreshRefused;
        }
    }
    interface Exchange { JSONObject refresh(String provider,JSONObject account) throws Exception; }
    private WorkBuddyAuth() {}
    static String origin(String provider) {
        if("workbuddy".equals(provider))return "https://copilot.tencent.com";
        if("workbuddy-ai".equals(provider))return "https://www.workbuddy.ai";
        throw new IllegalArgumentException("Unsupported WorkBuddy provider");
    }
    static String providerOfOrigin(String url) {
        if("https://copilot.tencent.com".equals(url))return "workbuddy";
        if("https://www.workbuddy.ai".equals(url))return "workbuddy-ai";
        throw new IllegalArgumentException("Untrusted WorkBuddy login origin");
    }
    private static String text(JSONObject o,String key) {
        Object v=o.opt(key); String value=v instanceof String?(String)v:v instanceof Number?v.toString():"";
        if(!safe(value))throw new IllegalArgumentException("Invalid WorkBuddy response field");
        return value.trim();
    }
    private static boolean safe(String s){if(s.length()>16384)return false;for(int i=0;i<s.length();i++)if(s.charAt(i)<32||s.charAt(i)==127)return false;return true;}
    private static long normalizeEpochMs(long raw) {
        if (raw <= 0L) return 0L;
        if (raw < 10_000_000_000L && raw < Long.MAX_VALUE / 1000L) return raw * 1000L;
        return raw;
    }
    static JSONObject merge(JSONObject previous,JSONObject answer) throws IOException {
        JSONObject out=previous==null?new JSONObject():new JSONObject(previous.toString());
        String prevAccess=previous==null?"":previous.optString("access",previous.optString("token",""));
        String access=text(answer,"accessToken");if(access.isEmpty())access=text(answer,"access_token");if(access.isEmpty())access=text(answer,"token");
        if(access.isEmpty() || !safe(access))throw new Failure("invalid token response",false,0);
        boolean accessChanged=previous==null || !access.equals(prevAccess);
        out.put("access",access).put("token",access).put("type","oauth");
        String refresh=text(answer,"refreshToken");if(refresh.isEmpty())refresh=text(answer,"refresh_token");
        if(!refresh.isEmpty()){if(!safe(refresh))throw new Failure("invalid refresh response",false,0);out.put("refresh",refresh);}
        long now=System.currentTimeMillis();
        boolean hasAccessExpiry=false,hasRefreshExpiry=false;
        for(String[] fields:new String[][]{{"expiresAt","expiresIn","expires"},{"refreshExpiresAt","refreshExpiresIn","refreshExpiresAt"}}){
            long at=normalizeEpochMs(answer.optLong(fields[0],0)),seconds=answer.optLong(fields[1],0);
            if(at>0){
                out.put(fields[2],at);
                if("expires".equals(fields[2]))hasAccessExpiry=true;
                if("refreshExpiresAt".equals(fields[2]))hasRefreshExpiry=true;
            }
            else if(seconds>0 && seconds<(Long.MAX_VALUE-now)/1000){
                out.put(fields[2],now+seconds*1000);
                if("expires".equals(fields[2]))hasAccessExpiry=true;
                if("refreshExpiresAt".equals(fields[2]))hasRefreshExpiry=true;
            }
        }
        if(!refresh.isEmpty() && !hasRefreshExpiry){
            long refreshExp=jwtClaimSeconds(refresh,"exp");
            if(refreshExp>0 && refreshExp<Long.MAX_VALUE/1000L) out.put("refreshExpiresAt",refreshExp*1000L);
            else if (previous == null || !refresh.equals(previous.optString("refresh", ""))) out.remove("refreshExpiresAt");
        }
        for(String field:new String[]{"domain","tokenType"}){String v=text(answer,field);if(!v.isEmpty()){if(!safe(v))throw new Failure("invalid account response",false,0);out.put(field,v);}}
        if(!hasAccessExpiry && (accessChanged || !out.has("expires"))){
            long exp=jwtClaimSeconds(access,"exp");
            if(exp>0 && exp<Long.MAX_VALUE/1000L) out.put("expires",exp*1000L);
            else if(accessChanged) out.remove("expires");
        }
        return out;
    }
    static JSONObject jwtClaims(String token){
        if(token==null || token.isEmpty())return null;
        try{
            String[] parts=token.split("[.]");
            if(parts.length<2 || parts[1].isEmpty())return null;
            String p=parts[1].replace('-','+').replace('_','/');
            while(p.length()%4!=0)p+="=";
            byte[] decoded=decode64(p);
            return new JSONObject(new String(decoded,StandardCharsets.UTF_8));
        }catch(Exception ignored){return null;}
    }
    private static long jwtClaimSeconds(String token,String claim){
        JSONObject claims=jwtClaims(token);
        return claims==null?0L:claims.optLong(claim,0L);
    }
    static boolean isRefreshable(JSONObject account,long now){
        if(account==null)return false;
        String refresh=account.optString("refresh","").trim();
        if(refresh.isEmpty() || !safe(refresh))return false;
        long refreshExpiresAt=account.optLong("refreshExpiresAt",0L);
        return !(refreshExpiresAt>0L && now>=refreshExpiresAt);
    }
    static boolean isAccessUsable(JSONObject account,long now){
        if(account==null)return false;
        String access=account.optString("access","");
        if(access.isEmpty())access=account.optString("token","");
        if(access.isEmpty())return false;
        long expires=account.optLong("expires",0L);
        return expires<=0L || now<expires-EARLY_MS;
    }
    static long accessLifetimeMs(JSONObject account){
        if(account==null)return 0L;
        String access=account.optString("access","");
        if(access.isEmpty())access=account.optString("token","");
        JSONObject claims=jwtClaims(access);
        if(claims==null)return 0L;
        long iat=claims.optLong("iat",0L), exp=claims.optLong("exp",0L);
        if(iat<=0L || exp<=iat || exp-iat>Long.MAX_VALUE/1000L)return 0L;
        return (exp-iat)*1000L;
    }
    static long accessIssuedAtMs(JSONObject account){
        if(account==null)return 0L;
        String access=account.optString("access","");
        if(access.isEmpty())access=account.optString("token","");
        long iat=jwtClaimSeconds(access,"iat");
        return iat>0L && iat<Long.MAX_VALUE/1000L?iat*1000L:0L;
    }
    static long accessAgeMs(JSONObject account,long now){
        long iatMs=accessIssuedAtMs(account);
        return iatMs>0L?Math.max(0L,now-iatMs):0L;
    }
    /** 基于账号稳定身份生成 [0, AHEAD_JITTER_MAX_MS) 内的确定性抖动，前后台判定完全一致。 */
    static long aheadJitterMs(JSONObject account){
        if(account==null)return 0L;
        String key=account.optString("id","").trim();
        if(key.isEmpty())key=account.optString("uid","").trim();
        if(key.isEmpty())key=account.optString("name","").trim();
        if(key.isEmpty())return 0L;
        try{
            byte[] h=MessageDigest.getInstance("SHA-256").digest(("workbuddy-ahead-jitter:" + key).getBytes(StandardCharsets.UTF_8));
            long v=0L;
            for(int i=0;i<8;i++)v=(v<<8)|(h[i]&0xFFL);
            v&=Long.MAX_VALUE;
            return v%AHEAD_JITTER_MAX_MS;
        }catch(Exception fallback){
            return Math.floorMod((long)key.hashCode(),AHEAD_JITTER_MAX_MS);
        }
    }
    static boolean needsAheadRenewal(JSONObject account,long now){
        if(!isRefreshable(account,now))return false;
        long expires=account.optLong("expires",0L);
        long left=expires-now;
        long jitter=aheadJitterMs(account);
        long aheadWindow=AHEAD_MS+jitter;
        long agedThreshold=Math.max(LEAD_MS,AGED_MS-jitter);
        return left>0L && accessLifetimeMs(account)>=LONG_MS
                && (left<=aheadWindow || accessAgeMs(account,now)>=agedThreshold);
    }
    static long scheduledDeadlineMs(JSONObject account,long now){
        if(!isRefreshable(account,now))return Long.MAX_VALUE;
        long expires=account.optLong("expires",0L);
        if(expires<=0L)return Long.MAX_VALUE;
        long life=accessLifetimeMs(account);
        if(life>=LONG_MS){
            long jitter=aheadJitterMs(account);
            long aheadDue=expires-(AHEAD_MS+jitter);
            long iatMs=accessIssuedAtMs(account);
            long agedDue=iatMs+Math.max(LEAD_MS,AGED_MS-jitter);
            return iatMs>0L?Math.min(aheadDue,agedDue):aheadDue;
        }
        long lead=(life<=0L || life>LEAD_MS)?LEAD_MS:EARLY_MS;
        return expires-lead;
    }
    static boolean tokensChanged(JSONObject before,JSONObject after){
        if(before==null || after==null)return true;
        for(String k:new String[]{"access","refresh","domain","tokenType"}){
            if(!before.optString(k,"").equals(after.optString(k,"")))return true;
        }
        return false;
    }
    private static byte[] decode64(String value)throws Exception {
        // Existing Android-compatible decoder; no java.util.Base64 API26 dependency.
        Class<?> base=Class.forName("android.util.Base64");
        try{return (byte[])base.getMethod("decode",String.class,int.class).invoke(null,value,0);}catch(Exception stub){
            return (byte[])Class.forName("java.util.Base64$Decoder").getMethod("decode",String.class)
                    .invoke(Class.forName("java.util.Base64").getMethod("getDecoder").invoke(null),value);
        }
    }
    static JSONObject loginAccount(String provider,JSONObject answer,String name) throws IOException {
        JSONObject out=merge(null,answer);out.put("name",name).put("enabled",true);
        if(!out.has("domain"))out.put("domain",URI.create(origin(provider)).getHost());
        applyIdentity(out,answer);
        return out;
    }
    static void applyIdentity(JSONObject account,JSONObject identity)throws IOException {
        WorkBuddyLogin.enterpriseValue(identity);
        for(String key:new String[]{"uid","enterpriseId","enterpriseName","email","nickname"}){
            String value=text(identity,key);if(!value.isEmpty()){if(!safe(value))throw new IOException("Invalid WorkBuddy identity");account.put(key,value);}
        }
        String phone=text(identity,"phoneNumber");
        if(!phone.isEmpty() && safe(phone) && account.optString("phone","").isEmpty()) account.put("phone",phone);
        if(account.optString("uid","").isEmpty()){String id=text(identity,"userId");if(!id.isEmpty()&&safe(id))account.put("uid",id);}
    }
    static JSONObject refreshCandidate(String provider,JSONObject account)throws Exception {
        return refreshCandidate(provider,account,WorkBuddyAuth::exchange);
    }
    static JSONObject refreshCandidate(String provider,JSONObject account,Exchange exchange)throws Exception {
        JSONObject snapshot=new JSONObject(account.toString());
        String refresh=snapshot.optString("refresh","");
        if(refresh.isEmpty() || !safe(refresh) || (snapshot.optLong("refreshExpiresAt",0)>0 && System.currentTimeMillis()>=snapshot.optLong("refreshExpiresAt",0)))
            throw new Failure("refresh unavailable; sign in again",true,401);
        JSONObject candidate=merge(snapshot,exchange.refresh(provider,snapshot));
        // A token answer must never silently change the selected owner or slot.
        return candidate;
    }
    static boolean definitelyNotSent(Throwable failure){return failure instanceof Failure&&((Failure)failure).notSent;}
    static Map<String,String> refreshHeaders(String host,JSONObject account)throws IOException {
        Map<String,String> headers=new LinkedHashMap<>();
        headers.put("Host",host);
        headers.put("Connection","close");
        headers.put("Content-Type","application/json");
        headers.put("Accept","application/json");
        headers.put("Accept-Encoding","identity");
        headers.put("User-Agent",USER_AGENT);
        headers.put("Content-Length","2");
        headers.put("X-Refresh-Token",account.optString("refresh"));
        headers.put("X-Auth-Refresh-Source","plugin");
        headers.put("X-Domain",account.optString("domain",host));
        String enterprise=WorkBuddyLogin.enterpriseValue(account);
        if(!enterprise.isEmpty()){headers.put("X-Enterprise-Id",enterprise);headers.put("X-Tenant-Id",enterprise);}
        return headers;
    }
    private static JSONObject exchange(String provider,JSONObject account)throws Exception {
        URI u=URI.create(origin(provider));Socket raw=null;SSLSocket tls=null;boolean sent=false;int status=0;
        long deadline=System.nanoTime()+30000000000L;
        try{
            raw=NetworkPolicy.capture().connectTunnel(u.getHost(),443,10000,15000);
            tls=(SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(raw,u.getHost(),443,true);
            SSLParameters parameters=tls.getSSLParameters();parameters.setEndpointIdentificationAlgorithm("HTTPS");tls.setSSLParameters(parameters);tls.setSoTimeout(15000);tls.startHandshake();
            String path="/v2/plugin/auth/token/refresh";
            Map<String,String> headers=refreshHeaders(u.getHost(),account);
            StringBuilder request=new StringBuilder("POST ").append(path).append(" HTTP/1.1").append(CRLF);
            for(Map.Entry<String,String> h:headers.entrySet()){if(!safe(h.getValue()))throw new Failure("invalid refresh headers",true,0);request.append(h.getKey()).append(": ").append(h.getValue()).append(CRLF);}
            request.append(CRLF).append("{}");if(request.length()>32768)throw new Failure("refresh headers too large",true,0);
            // The refresh credential is in the headers, so mark before the first write.
            sent=true;OutputStream out=tls.getOutputStream();out.write(request.toString().getBytes(StandardCharsets.UTF_8));out.flush();
            InputStream in=new BufferedInputStream(tls.getInputStream());String first=line(in,tls,deadline);String[] parts=first.split(" ",3);if(parts.length<2)throw new IOException("Invalid status");status=Integer.parseInt(parts[1]);
            Map<String,String> response=new HashMap<>();int total=first.length();
            while(true){String l=line(in,tls,deadline);total+=l.length();if(total>32768)throw new IOException("Headers too large");if(l.isEmpty())break;int colon=l.indexOf(':');if(colon>0)response.put(l.substring(0,colon).toLowerCase(Locale.ROOT),l.substring(colon+1).trim());}
            ByteArrayOutputStream body=new ByteArrayOutputStream();
            if("chunked".equalsIgnoreCase(response.get("transfer-encoding"))){
                while(true){String n=line(in,tls,deadline);int semi=n.indexOf(';');int size=Integer.parseInt(semi<0?n:n.substring(0,semi),16);if(size<0||size>1048576-body.size())throw new IOException("Body too large");if(size==0){while(!line(in,tls,deadline).isEmpty()){}break;}readExact(in,tls,deadline,body,size);if(!line(in,tls,deadline).isEmpty())throw new IOException("Invalid chunk");}
            }else if(response.containsKey("content-length")){
                long length=Long.parseLong(response.get("content-length"));if(length<0||length>1048576)throw new IOException("Body too large");readExact(in,tls,deadline,body,(int)length);
            }else{byte[] b=new byte[4096];int n;while(true){timeout(tls,deadline);n=in.read(b);if(n<0)break;if(body.size()+n>1048576)throw new IOException("Body too large");body.write(b,0,n);}}
            String rawBody=new String(body.toByteArray(),StandardCharsets.UTF_8);
            JSONObject envelope=null;
            try{if(!rawBody.trim().isEmpty())envelope=new JSONObject(rawBody);}catch(Exception ignored){}
            int apiCode=envelope==null?0:envelope.optInt("code",0);
            boolean invalidGrant = status == 401 || apiCode == 12153
                    || (envelope != null && "invalid_grant".equalsIgnoreCase(envelope.optString("error", "")));
            if(status<200||status>=300)throw new Failure("refresh HTTP "+status+(apiCode!=0?" code "+apiCode:""),false,status,apiCode,invalidGrant);
            if(envelope==null)throw new Failure("invalid refresh JSON",false,status,0,false);
            Object code=envelope.opt("code");
            if(invalidGrant || (code!=null && code!=JSONObject.NULL && !"0".equals(String.valueOf(code)))) {
                throw new Failure("refresh refused"+(apiCode!=0?" ("+apiCode+")":""),false,status,apiCode,invalidGrant);
            }
            JSONObject data=envelope.optJSONObject("data");return data==null?envelope:data;
        }catch(Exception failure){if(failure instanceof Failure)throw failure;throw new Failure(sent?"refresh result unknown; sign in again":"refresh not sent",!sent,status);}
        finally{if(tls!=null)try{tls.close();}catch(Exception ignored){}else if(raw!=null)try{raw.close();}catch(Exception ignored){}}
    }
    private static void timeout(Socket socket,long deadline)throws IOException {long remaining=(deadline-System.nanoTime())/1000000;if(remaining<=0)throw new SocketTimeoutException("Refresh deadline");socket.setSoTimeout((int)Math.max(1,Math.min(15000,remaining)));}
    private static String line(InputStream in,Socket socket,long deadline)throws IOException {
        ByteArrayOutputStream b=new ByteArrayOutputStream();int previous=-1;
        while(b.size()<32768){timeout(socket,deadline);int c=in.read();if(c<0)throw new EOFException();if(previous==13&&c==10){byte[] bytes=b.toByteArray();return new String(bytes,0,bytes.length-1,StandardCharsets.US_ASCII);}b.write(c);previous=c;}
        throw new IOException("Line too large");
    }
    private static void readExact(InputStream in,Socket socket,long deadline,ByteArrayOutputStream out,int n)throws IOException {byte[] b=new byte[4096];while(n>0){timeout(socket,deadline);int got=in.read(b,0,Math.min(b.length,n));if(got<=0)throw new EOFException();out.write(b,0,got);n-=got;}}
}
