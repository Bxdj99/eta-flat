package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.util.LinkedHashMap;

/** Reconciles a cumulative account/session bill with a single finished inference. */
final class TraeSettlement {
    private static final int MAX_SESSIONS = 128;
    private final LinkedHashMap<String, Slot> sessions = new LinkedHashMap<>(16, 0.75f, true);

    static final class Reading {
        final long input, output, cache;
        final java.math.BigDecimal credits;
        Reading(long input,long output,long cache,java.math.BigDecimal credits) {
            this.input=input; this.output=output; this.cache=cache; this.credits=credits;
        }
    }

    private static final class Slot {
        int active;
        boolean unsafe;
        Reading baseline;
    }

    interface Reader { Reading read() throws Exception; }

    final class Turn implements AutoCloseable {
        private final Slot slot;
        private boolean closed, completed;
        Turn(Slot slot) {this.slot=slot;}

        JSONObject finish(JSONObject usage,Reader reader) {
            synchronized(TraeSettlement.this) {
                if(closed || completed || slot.unsafe || usage==null)return usage;
                completed=true;
            }
            Reading reading;
            try {reading=reader.read();} catch(Exception unavailable) {reading=null;}
            synchronized(TraeSettlement.this) {
                if(closed || slot.unsafe)return usage;
                Reading before=slot.baseline;
                long input=reading==null?-1:reading.input-(before==null?0:before.input);
                long output=reading==null?-1:reading.output-(before==null?0:before.output);
                if(input<=0 || output<0 || input!=usage.optLong("prompt_tokens",-1)
                        || output!=usage.optLong("completion_tokens",-1)) {
                    // An unsettled or ambiguous turn can never be billed as the next turn.
                    slot.unsafe=true; return usage;
                }
                slot.baseline=reading;
                long baselineCache=before==null?0:before.cache;
                long cache=baselineCache<0 || reading.cache<0?-1:reading.cache-baselineCache;
                JSONObject enriched=new JSONObject(usage.toString());
                Long prior=CacheUsage.read(usage);
                if(cache>=0 && cache<=input && (prior==null || prior==0 && usage.optBoolean("magpie_cache_unknown",false))) {
                    JSONObject details=enriched.optJSONObject("prompt_tokens_details");
                    if(details==null)details=new JSONObject();
                    details.put("cached_tokens",cache);
                    enriched.put("prompt_tokens_details",details);
                    enriched.remove("magpie_cache_unknown");
                }
                java.math.BigDecimal baselineCredits=before==null?java.math.BigDecimal.ZERO:before.credits;
                if(reading.credits!=null && baselineCredits!=null) {
                    java.math.BigDecimal delta=reading.credits.subtract(baselineCredits);
                    if(delta.signum()>=0)enriched.put("credits",delta);
                }
                return enriched;
            }
        }

        @Override public void close() {
            synchronized(TraeSettlement.this) {
                if(closed)return;
                closed=true;
                if(!completed)slot.unsafe=true;
                slot.active--;
            }
        }
    }

    synchronized Turn begin(String key) {
        Slot slot=sessions.get(key);
        if(slot==null) {
            if(sessions.size()==MAX_SESSIONS) {
                java.util.Iterator<Slot> it=sessions.values().iterator();
                while(it.hasNext()) {
                    if(it.next().active==0){it.remove();break;}
                }
                if(sessions.size()==MAX_SESSIONS)return null;
            }
            slot=new Slot(); sessions.put(key,slot);
        }
        if(slot.active++!=0)slot.unsafe=true;
        return new Turn(slot);
    }

    private static Object field(JSONObject object,String first,String second) {
        Object value=object.opt(first);return value==null || value==JSONObject.NULL?object.opt(second):value;
    }

    private static java.math.BigDecimal number(Object value) {
        if(!(value instanceof Number) && !(value instanceof String))return null;
        String text=value.toString();
        if(!text.matches("[0-9]{1,15}(?:[.][0-9]{1,12})?"))return null;
        return new java.math.BigDecimal(text);
    }

    private static long count(Object value) {
        java.math.BigDecimal n=number(value);
        if(n==null)return -1;
        try {return n.longValueExact();} catch(ArithmeticException invalid) {return -1;}
    }

    static Reading parse(JSONObject envelope) {
        if(envelope==null)return null;
        JSONObject data=envelope.optJSONObject("data");
        if(data==null)data=envelope;
        if(!"0".equals(data.optString("code",envelope.optString("code","0"))))return null;
        Object group=field(data,"user_usage_group_by_session","userUsageGroupBySession");
        JSONObject bill=group instanceof JSONObject?(JSONObject)group:data;
        Object extra=field(bill,"extra_info","extraInfo");
        if(!(extra instanceof JSONObject))return null;
        JSONObject info=(JSONObject)extra;
        long input=count(field(info,"input_token","inputToken")), output=count(field(info,"output_token","outputToken"));
        long cache=count(field(info,"cache_read_token","cacheReadToken"));
        if(input<0 || output<0 || cache>input || input==0 && output==0)return null;
        java.math.BigDecimal credits=null;
        Object source=field(bill,"credits_by_source","creditsBySource");
        if(source instanceof JSONObject && ((JSONObject)source).length()>0) {
            JSONObject values=(JSONObject)source;
            credits=java.math.BigDecimal.ZERO;
            for(java.util.Iterator<String> keys=values.keys();keys.hasNext();) {
                java.math.BigDecimal fee=number(values.opt(keys.next()));
                if(fee==null){credits=null;break;}
                credits=credits.add(fee);
            }
        } else {
            credits=number(field(bill,"credits_float","creditsFloat"));
            if(credits==null)credits=number(field(bill,"credits_consumed","consumed_credits"));
        }
        return new Reading(input,output,cache,credits);
    }
}
