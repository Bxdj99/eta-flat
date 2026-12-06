package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;

final class CatPawUsage {
    private static final String[] COUNTERS={"prompt_tokens","completion_tokens","total_tokens"};
    private static final String[] CACHE={"cached_tokens","cache_write_tokens"};

    private CatPawUsage() {}

    private static Long counter(JSONObject object,String... keys) {
        if(object==null)return null;
        Long zero=null;
        for(String key:keys) {
            Object raw=object.opt(key);
            if(!(raw instanceof Number))continue;
            double n=((Number)raw).doubleValue();
            if(n>0 && n<=Integer.MAX_VALUE && n==Math.rint(n))return (long)n;
            if(n==0)zero=0L;
        }
        return zero;
    }

    static JSONObject fromFrame(JSONObject frame) {
        JSONObject context=frame.optJSONObject("contextInfo");
        if(context==null)return null;
        JSONObject usage=context.optJSONObject("usage");
        if(usage==null)usage=context;
        Long input=counter(usage,"prompt_tokens","promptTokens");
        Long output=counter(usage,"completion_tokens","completionTokens");
        Long read=counter(usage,"cache_read_tokens","cacheReadTokens");
        Long write=counter(usage,"cache_write_tokens","cacheWriteTokens");
        Long total=counter(usage,"total_tokens","totalTokens");
        JSONObject result=new JSONObject(), details=new JSONObject();
        if(read!=null)details.put(CACHE[0],read);
        if(write!=null)details.put(CACHE[1],write);
        if(details.length()>0)result.put("prompt_tokens_details",details);
        if(input!=null) {
            long inclusive=input+(read==null?0:read)+(write==null?0:write);
            if(total!=null && output!=null && total>=output && total-output>=inclusive)inclusive=total-output;
            if(inclusive<=Integer.MAX_VALUE)result.put(COUNTERS[0],inclusive);
        }
        if(output!=null)result.put(COUNTERS[1],output);
        if(total!=null)result.put(COUNTERS[2],total);
        else if(result.has(COUNTERS[0]) && output!=null)result.put(COUNTERS[2],result.optLong(COUNTERS[0])+output);
        return result.length()==0?null:result;
    }

    private static void sum(JSONObject out,JSONObject first,JSONObject second,String[] keys) {
        for(String key:keys) {
            Long a=counter(first,key), b=counter(second,key);
            if(a!=null && b!=null && a+b<=Integer.MAX_VALUE)out.put(key,a+b);
        }
    }

    /** Only publish complete totals when both independent turns reported a dimension. */
    static JSONObject bothTurns(JSONObject first,JSONObject second) {
        if(first==null || second==null)return null;
        JSONObject out=new JSONObject(), details=new JSONObject();
        sum(out,first,second,COUNTERS);
        sum(details,first.optJSONObject("prompt_tokens_details"),second.optJSONObject("prompt_tokens_details"),CACHE);
        if(details.length()>0)out.put("prompt_tokens_details",details);
        return out.length()==0?null:out;
    }

    static JSONObject chunk(String id,long created,String model,JSONObject usage) {
        return new JSONObject().put("id",id).put("created",created).put("model",model)
            .put("object","chat.completion.chunk").put("choices",new com.gaeul.allin.json.JSONArray()).put("usage",usage);
    }
}
