package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TreeSet;

/** Scoped in-memory round trips for signed Chat tool replies. */
final class WorkBuddyChatSignatures {
    private static final int MAX_TURNS = 64, MAX_CHARS = 65536, MAX_IDS = 64;
    private static final long TTL_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(20);
    private final LinkedHashMap<String, Turn> turns = new LinkedHashMap<>(16, 0.75f, true);

    private static final class Turn {
        final String fields, reasoning;
        final long created = System.nanoTime();
        Turn(String fields, String reasoning) { this.fields=fields; this.reasoning=reasoning; }
    }

    private static void collect(Set<String> ids, JSONArray calls) {
        for (int i=0; calls!=null && i<calls.length(); i++) {
            JSONObject call=calls.optJSONObject(i);
            String id=call==null?"":call.optString("id", "");
            if(id.isEmpty())continue;
            if(id.length()>256 || ids.size()>=MAX_IDS && !ids.contains(id))throw new IllegalArgumentException();
            ids.add(id);
        }
    }

    private static String key(String scope, Set<String> ids) { return scope+new JSONArray(ids).toString(); }

    synchronized void restore(String scope, JSONObject body) {
        JSONArray messages=body.optJSONArray("messages");
        for (int i=0; messages!=null && i<messages.length(); i++) {
            JSONObject message=messages.optJSONObject(i);
            if(message==null || !"assistant".equals(message.optString("role")) || message.has("extra_fields"))continue;
            Set<String> calls=new TreeSet<>();
            try {collect(calls,message.optJSONArray("tool_calls"));} catch(IllegalArgumentException invalid){continue;}
            if(calls.isEmpty())continue;
            String key=key(scope,calls);
            Turn turn=turns.get(key);
            if(turn==null)continue;
            if(System.nanoTime()-turn.created>TTL_NANOS){turns.remove(key);continue;}
            String reasoning=message.optString("reasoning", "");
            if(!reasoning.isEmpty() && !reasoning.equals(turn.reasoning))continue;
            message.put("extra_fields",new JSONObject(turn.fields));
            if(reasoning.isEmpty() && !turn.reasoning.isEmpty())message.put("reasoning",turn.reasoning);
        }
    }

    private synchronized void remember(String scope,Set<String> ids,JSONObject fields,String reasoning) {
        turns.put(key(scope,ids),new Turn(fields.toString(),reasoning));
        if(turns.size()>MAX_TURNS)turns.remove(turns.keySet().iterator().next());
    }

    final class Tap {
        private final String scope;
        private final RequestContext request;
        private final Set<String> calls=new TreeSet<>();
        private final StringBuilder reasoning=new StringBuilder();
        private final JSONObject fields=new JSONObject();
        private boolean complete, ended;
        Tap(String scope,RequestContext request) {this.scope=scope;this.request=request;}

        private void merge(JSONObject incoming) {
            for(Iterator<String> it=incoming.keys();it.hasNext();) {
                String key=it.next();
                JSONObject next=incoming.optJSONObject(key), prior=fields.optJSONObject(key);
                if(next==null || prior==null){fields.put(key,incoming.opt(key));continue;}
                for(Iterator<String> sub=next.keys();sub.hasNext();) {String child=sub.next();prior.put(child,next.opt(child));}
            }
        }

        void event(String data) {
            if(ended || request.isCancelled())return;
            if("[DONE]".equals(data)) {
                ended=true;
                JSONObject detail=fields.optJSONObject("reasoning_detail");
                if(complete && !calls.isEmpty() && detail!=null && detail.opt("content_signature") instanceof String
                        && !detail.optString("content_signature").isEmpty() && (!detail.has("text") || detail.opt("text") instanceof String)
                        && (!fields.has("_meta") || fields.optJSONObject("_meta")!=null)) {
                    remember(scope,calls,fields,reasoning.length()>0?reasoning.toString():detail.optString("text", ""));
                }
                return;
            }
            if(data.length()>MAX_CHARS*16){ended=true;return;}
            try {
                JSONObject frame=new JSONObject(data);
                if(!frame.isNull("error")){ended=true;return;}
                JSONArray choices=frame.optJSONArray("choices");
                for(int i=0;choices!=null && i<choices.length();i++) {
                    JSONObject choice=choices.optJSONObject(i);
                    if(choice==null || choice.optInt("index",0)!=0)continue;
                    if(!choice.isNull("finish_reason"))complete="tool_calls".equals(choice.optString("finish_reason"));
                    JSONObject value=choice.optJSONObject("delta");
                    if(value==null)value=choice.optJSONObject("message");
                    if(value==null)continue;
                    collect(calls,value.optJSONArray("tool_calls"));
                    String text=value.optString("reasoning_content",value.optString("reasoning", ""));
                    if(text.length()>MAX_CHARS-reasoning.length()){ended=true;return;}
                    reasoning.append(text);
                    JSONObject extra=value.optJSONObject("extra_fields");
                    if(extra!=null){merge(extra);if(fields.toString().length()>MAX_CHARS){ended=true;return;}}
                }
            } catch(RuntimeException invalid) {ended=true;}
        }
    }
}
