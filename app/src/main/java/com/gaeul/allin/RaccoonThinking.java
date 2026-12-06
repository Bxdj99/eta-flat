package com.gaeul.allin;

import java.util.Locale;
import java.util.TreeMap;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

final class RaccoonThinking {
    private RaccoonThinking() {}

    static void apply(JSONObject payload,JSONObject catalog,String model) {
        if(catalog==null || model==null || !payload.has("reasoning_effort"))return;
        JSONObject entry=catalog.optJSONObject(model);
        if(entry==null)entry=catalog.optJSONObject(model.endsWith("-p")?model.substring(0,model.length()-2):model+"-p");
        JSONObject params=entry==null?null:entry.optJSONObject("params");
        JSONObject thinking=params==null?null:params.optJSONObject("raccoon_thinking");
        JSONArray levels=thinking==null?null:thinking.optJSONArray("display_levels");
        if(levels==null)return;
        TreeMap<Integer,String> allowed=new TreeMap<>();
        java.util.HashMap<String,String> byLabel=new java.util.HashMap<>();
        for(int i=0;i<levels.length();i++) {
            JSONObject level=levels.optJSONObject(i);
            if(level==null)continue;
            String value=level.optString("value",level.optString("level", "")).trim();
            if(value.matches("(?i)level[_-]?[1-5]")) {
                allowed.put(value.charAt(value.length()-1)-'0',value);
                String label=level.optString("label","").trim().toLowerCase(Locale.ROOT);
                if(!label.isEmpty()&&!byLabel.containsKey(label))byLabel.put(label,value);
            }
        }
        if(allowed.isEmpty())return;
        String effort=payload.optString("reasoning_effort", "").trim().toLowerCase(Locale.ROOT);
        payload.remove("reasoning_effort");
        if("none".equals(effort)||"off".equals(effort)||"disabled".equals(effort)) {
            payload.remove("raccoon_thinking_level");
            return;
        }
        String labelled=byLabel.get(effort);
        if(labelled!=null) { payload.put("raccoon_thinking_level",labelled); return; }
        int requested;
        switch(effort) {
            case "minimal": requested=1; break;
            case "low": requested=2; break;
            case "medium": requested=3; break;
            case "high": requested=4; break;
            case "max": case "xhigh": requested=5; break;
            default:
                if(!effort.matches("(?:level[_-]?)?[1-5]"))return;
                requested=effort.charAt(effort.length()-1)-'0';
        }
        java.util.Map.Entry<Integer,String> supported=allowed.ceilingEntry(requested);
        payload.put("raccoon_thinking_level",(supported==null?allowed.lastEntry():supported).getValue());
    }
}
