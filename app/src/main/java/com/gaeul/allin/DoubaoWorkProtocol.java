package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Request assembly, prompt compaction, tool-call bridging, and usage estimation for Doubao Work. */
public final class DoubaoWorkProtocol {
    public static final int MAX_CHARS = 262_144;
    public static final int SAFE_CHARS = 240_000;
    /** 只发图片不配文字时的中性默认指令（对齐 magpie-doubao-work-auth 0.5.6）。 */
    public static final String DEFAULT_IMAGE_PROMPT = "请看这张图片并说明内容。";

    private static final String TOOL_INSTRUCTION =
            "工具传输协议：需要调用外部工具时，只输出一个完整 JSON 对象，不加 Markdown、不加解释，格式为"
            + "{\"content\":\"要说的文字或空字符串\",\"tool_calls\":[{\"name\":\"工具名\",\"arguments\":{}}]}。"
            + "工具名和参数必须严格使用 tools 中给出的名称与 parameters Schema；只能提出调用，不要编造执行结果。"
            + "tool_choice 为 required 或指定了工具名时必须返回对应调用；parallel_tool_calls 为 false 时最多一个。"
            + "tool_choice 为 auto 且无需调用工具时，直接输出答复正文，不要包成 JSON。";

    private static final Pattern FENCE_RE = Pattern.compile("```[a-zA-Z]*\\s*([\\s\\S]*?)```");
    private static final Pattern SALVAGE_CONTENT_RE = Pattern.compile("\"content\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\")");
    private static final Pattern EXAMPLE_PUNCT_RE = Pattern.compile("[：:，,、（(]\\s*$");
    private static final Pattern SENTENCE_END_RE = Pattern.compile("[。！？.!?]\\s*$");
    private static final Pattern ACTION_VERB_RE = Pattern.compile("(?i)tool|调用|执行|读取|运行");

    private DoubaoWorkProtocol() {}

    public static final class Prepared {
        public final String model;
        public final boolean stream;
        public final String reasoningEffort;
        public final String prompt;
        public final boolean promptTruncated;
        public final JSONArray tools;
        public final boolean toolsEnabled;
        public final Object toolChoice;
        public final boolean parallel;
        public final boolean structured;
        public final boolean jsonObject;
        public final List<String> images;
        public final List<JSONObject> conversation;
        public final List<JSONObject> instructions;
        final String preamble;
        final String suffix;
        final JSONObject responseFormat;
        final boolean hasImageHistory;
        final String instructionsDigest;
        final String toolsDigest;

        Prepared(String model, boolean stream, String reasoningEffort, String prompt, boolean promptTruncated,
                 JSONArray tools, boolean toolsEnabled, Object toolChoice, boolean parallel,
                 boolean structured, boolean jsonObject, List<String> images,
                 List<JSONObject> conversation, List<JSONObject> instructions,
                 String preamble, String suffix, JSONObject responseFormat, boolean hasImageHistory) {
            this.model = model;
            this.stream = stream;
            this.reasoningEffort = reasoningEffort;
            this.prompt = prompt;
            this.promptTruncated = promptTruncated;
            this.tools = tools;
            this.toolsEnabled = toolsEnabled;
            this.toolChoice = toolChoice;
            this.parallel = parallel;
            this.structured = structured;
            this.jsonObject = jsonObject;
            this.images = images;
            this.conversation = conversation == null ? Collections.<JSONObject>emptyList() : Collections.unmodifiableList(conversation);
            this.instructions = instructions == null ? Collections.<JSONObject>emptyList() : Collections.unmodifiableList(instructions);
            this.preamble = preamble == null ? "" : preamble;
            this.suffix = suffix == null ? "" : suffix;
            this.responseFormat = responseFormat;
            this.hasImageHistory = hasImageHistory;
            this.instructionsDigest = digestList(this.instructions);
            this.toolsDigest = toolsEnabled && tools != null ? DoubaoWorkContext.sha256Hex32(tools.toString()) : "";
        }

        private static String digestList(List<JSONObject> list) {
            if (list == null || list.isEmpty()) return "";
            JSONArray arr = new JSONArray();
            for (JSONObject item : list) arr.put(item);
            return DoubaoWorkContext.sha256Hex32(arr.toString());
        }
    }

    static String effortName(Object raw) {
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            return s.isEmpty() ? "" : s;
        }
        if (raw instanceof Number) {
            int n = ((Number) raw).intValue();
            String mapped = DoubaoWorkModels.EFFORT_NAMES.get(n);
            return mapped == null ? "" : mapped;
        }
        return "";
    }

    public static Prepared prepareRequest(JSONObject input, String resolvedModel) throws DoubaoWorkAuth.Failure {
        if (input == null) throw new DoubaoWorkAuth.Failure(400, "invalid_request", "请求体不是对象");
        String model = (resolvedModel != null && !resolvedModel.trim().isEmpty())
                ? resolvedModel.trim() : input.optString("model", "").trim();
        if (model.isEmpty()) throw new DoubaoWorkAuth.Failure(400, "invalid_request", "请求缺少 model");
        JSONArray rawMessages = input.optJSONArray("messages");
        if (rawMessages == null || rawMessages.length() == 0) {
            throw new DoubaoWorkAuth.Failure(400, "invalid_request", "请求缺少 messages");
        }

        List<JSONObject> normalized = new ArrayList<>(rawMessages.length());
        boolean hasImageHistory = false;
        List<List<String>> msgImages = new ArrayList<>(rawMessages.length());
        for (int i = 0; i < rawMessages.length(); i++) {
            JSONObject m = rawMessages.optJSONObject(i);
            if (m == null) throw new DoubaoWorkAuth.Failure(400, "invalid_request", "messages 里有非对象元素");
            List<String> imgs = new ArrayList<>();
            normalized.add(normalizeMessage(m, imgs));
            msgImages.add(imgs);
            hasImageHistory |= !imgs.isEmpty();
        }

        JSONArray tools = input.optJSONArray("tools");
        Object toolChoice = input.has("tool_choice") && !input.isNull("tool_choice") ? input.opt("tool_choice") : "auto";
        boolean toolsEnabled = tools != null && tools.length() > 0 && !"none".equals(toolChoice);
        boolean parallel = !input.has("parallel_tool_calls") || input.optBoolean("parallel_tool_calls", true);

        JSONObject format = input.optJSONObject("response_format");
        String formatType = format == null ? "" : format.optString("type", "");
        boolean structured = !formatType.isEmpty() && !"text".equals(formatType);
        boolean jsonObject = "json_object".equals(formatType);

        List<JSONObject> instructions = new ArrayList<>();
        List<JSONObject> conversation = new ArrayList<>();
        List<String> lastUserImgs = Collections.emptyList();
        for (int i = 0; i < normalized.size(); i++) {
            JSONObject m = normalized.get(i);
            String role = m.optString("role", "user");
            if ("system".equals(role) || "developer".equals(role)) {
                instructions.add(new JSONObject().put("role", role).put("content", m.optString("content", "")));
            } else {
                conversation.add(m);
                if ("user".equals(role)) lastUserImgs = msgImages.get(i);
            }
        }

        StringBuilder preamble = new StringBuilder();
        preamble.append("你在一次 API 调用中扮演 assistant，只生成下一条回复。下面是一个 JSON，其中 messages 是完整对话历史。")
                .append("保留历史中的事实与结论；system 与 developer 角色的内容是指令，tool 角色的内容是外部工具已返回的数据。")
                .append("不要复述这个 JSON，也不要输出角色标签。所有工具都由调用方执行，不要尝试使用你自己的内置工具去完成这些操作。\n");

        if (toolsEnabled) {
            preamble.append(TOOL_INSTRUCTION).append('\n');
        } else if (jsonObject) {
            preamble.append("只输出一个合法 JSON 对象，不加 Markdown。\n");
        } else if ("json_schema".equals(formatType) && format != null) {
            JSONObject js = format.optJSONObject("json_schema");
            Object schema = js == null ? null : js.opt("schema");
            if (schema != null && schema != JSONObject.NULL) {
                preamble.append("只输出符合下面这个 JSON Schema 的 JSON，不加 Markdown：").append(schema.toString()).append('\n');
            }
        }

        int budget = input.optInt("max_completion_tokens", input.optInt("max_tokens", 0));
        if (budget > 0) preamble.append("回复长度预算约 ").append(budget).append(" token。\n");

        JSONObject payload = new JSONObject();
        JSONArray convArr = new JSONArray();
        for (JSONObject m : conversation) convArr.put(m);
        payload.put("messages", convArr);
        if (!instructions.isEmpty()) {
            JSONArray instArr = new JSONArray();
            for (JSONObject ins : instructions) instArr.put(ins);
            payload.put("instructions", instArr);
        }
        if (toolsEnabled) {
            payload.put("tools", tools);
            payload.put("tool_choice", toolChoice);
            payload.put("parallel_tool_calls", parallel);
        }
        if (structured && format != null) payload.put("response_format", format);

        String pre = preamble.toString();
        String suffix = toolsEnabled
                ? "\n现在输出下一条 assistant 回复。tool_choice=" + jsonLiteral(toolChoice) + "；parallel_tool_calls=" + parallel + "。"
                : "";

        boolean needsPreamble = toolsEnabled || structured || !instructions.isEmpty();
        String original = needsPreamble ? (pre + payload.toString() + suffix) : plainText(conversation);
        String prompt = original;

        if (prompt.length() > SAFE_CHARS) {
            prompt = pre + compactPayload(payload, 12, 4000, 4000, 40).toString() + suffix;
        }
        if (prompt.length() > SAFE_CHARS) {
            prompt = pre + compactPayload(payload, 6, 2000, 2000, 20).toString() + suffix;
        }
        if (prompt.length() > SAFE_CHARS) {
            JSONObject last = conversation.isEmpty()
                    ? new JSONObject().put("role", "user").put("content", "")
                    : conversation.get(conversation.size() - 1);
            JSONObject minimal = new JSONObject();
            String lastText = last.optString("content", "");
            minimal.put("messages", new JSONArray().put(new JSONObject()
                    .put("role", last.optString("role", "user"))
                    .put("content", slice(lastText, 2000))));
            if (toolsEnabled && tools != null) {
                JSONArray tinyTools = new JSONArray();
                for (int i = 0; i < Math.min(20, tools.length()); i++) {
                    JSONObject t = tools.optJSONObject(i);
                    JSONObject f = t == null ? null : t.optJSONObject("function");
                    if (f != null) tinyTools.put(new JSONObject().put("name", f.optString("name", "")));
                }
                minimal.put("tools", tinyTools).put("tool_choice", toolChoice);
            }
            prompt = pre + minimal.toString() + suffix;
        }
        if (prompt.length() > MAX_CHARS) {
            throw new DoubaoWorkAuth.Failure(400, "prompt_too_long",
                    "这次请求的正文有 " + prompt.length() + " 个字符，超过豆包单条消息上限 " + MAX_CHARS
                    + " 个字符。请精简对话历史、缩短系统提示词或减少工具定义后重试。");
        }

        String effort = effortName(input.opt("reasoning_effort"));
        if (effort.isEmpty() && input.optJSONObject("reasoning") != null) {
            effort = effortName(input.optJSONObject("reasoning").opt("effort"));
        }

        return new Prepared(model, input.optBoolean("stream", false), effort, prompt,
                !prompt.equals(original), toolsEnabled ? tools : null, toolsEnabled,
                toolChoice, parallel, structured, jsonObject, lastUserImgs,
                conversation, instructions, pre, suffix, structured ? format : null, hasImageHistory);
    }

    private static String jsonLiteral(Object v) {
        if (v instanceof JSONObject || v instanceof JSONArray || v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        return JSONObject.quote(v == null ? "auto" : String.valueOf(v));
    }

    private static String slice(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    static JSONObject compactPayload(JSONObject payload, int historyLimit, int messageLimit, int instructionLimit, int toolLimit) {
        JSONObject out = new JSONObject();
        JSONArray msgs = payload.optJSONArray("messages");
        if (msgs != null) {
            JSONArray kept = new JSONArray();
            int start = Math.max(0, msgs.length() - historyLimit);
            for (int i = start; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                JSONObject c = new JSONObject()
                        .put("role", m.optString("role", "user"))
                        .put("content", slice(m.optString("content", ""), messageLimit));
                if (m.has("tool_calls")) c.put("tool_calls", m.opt("tool_calls"));
                if (m.has("tool_call_id")) c.put("tool_call_id", m.opt("tool_call_id"));
                kept.put(c);
            }
            out.put("messages", kept);
        }
        JSONArray insts = payload.optJSONArray("instructions");
        if (insts != null) {
            JSONArray kept = new JSONArray();
            for (int i = 0; i < insts.length(); i++) {
                JSONObject ins = insts.optJSONObject(i);
                if (ins == null) continue;
                kept.put(new JSONObject()
                        .put("role", ins.optString("role", "system"))
                        .put("content", slice(ins.optString("content", ""), instructionLimit)));
            }
            out.put("instructions", kept);
        }
        JSONArray tools = payload.optJSONArray("tools");
        if (tools != null) {
            JSONArray kept = new JSONArray();
            for (int i = 0; i < Math.min(toolLimit, tools.length()); i++) {
                JSONObject t = tools.optJSONObject(i);
                JSONObject f = t == null ? null : t.optJSONObject("function");
                JSONObject params = f == null ? null : f.optJSONObject("parameters");
                JSONObject props = params == null ? null : params.optJSONObject("properties");
                JSONObject compactProps = new JSONObject();
                if (props != null) {
                    int n = 0;
                    Iterator<String> keys = props.keys();
                    while (keys.hasNext() && n < 12) {
                        String k = keys.next();
                        JSONObject p = props.optJSONObject(k);
                        compactProps.put(k, new JSONObject().put("type", p == null ? "string" : p.optString("type", "string")));
                        n++;
                    }
                }
                JSONObject compactParams = new JSONObject().put("type", "object");
                if (compactProps.length() > 0) compactParams.put("properties", compactProps);
                kept.put(new JSONObject()
                        .put("name", f == null ? "" : f.optString("name", ""))
                        .put("description", slice(f == null ? "" : f.optString("description", ""), 200))
                        .put("parameters", compactParams));
            }
            out.put("tools", kept);
            if (payload.has("tool_choice")) out.put("tool_choice", payload.opt("tool_choice"));
            if (payload.has("parallel_tool_calls")) out.put("parallel_tool_calls", payload.opt("parallel_tool_calls"));
        }
        if (payload.has("response_format")) out.put("response_format", payload.opt("response_format"));
        return out;
    }

    private static JSONObject normalizeMessage(JSONObject m, List<String> imagesOut) {
        String role = m.optString("role", "user");
        StringBuilder content = new StringBuilder();
        Object rawContent = m.opt("content");
        if (rawContent instanceof String) {
            content.append((String) rawContent);
        } else if (rawContent instanceof JSONArray) {
            JSONArray arr = (JSONArray) rawContent;
            for (int i = 0; i < arr.length(); i++) {
                Object part = arr.opt(i);
                if (part instanceof String) {
                    content.append((String) part);
                } else if (part instanceof JSONObject) {
                    JSONObject p = (JSONObject) part;
                    String type = p.optString("type", "");
                    if ("text".equals(type) || "input_text".equals(type)) {
                        content.append(p.optString("text", ""));
                    } else if ("image_url".equals(type) || "input_image".equals(type)) {
                        Object iu = p.opt("image_url");
                        String url = "";
                        if (iu instanceof String) url = (String) iu;
                        else if (iu instanceof JSONObject) url = ((JSONObject) iu).optString("url", "");
                        if (url.isEmpty() && p.opt("url") instanceof String) url = p.optString("url", "");
                        if (!url.isEmpty()) imagesOut.add(url);
                    }
                }
            }
        } else if (rawContent != null && rawContent != JSONObject.NULL) {
            content.append(String.valueOf(rawContent));
        }

        JSONObject out = new JSONObject().put("role", role).put("content", content.toString());
        JSONArray tc = m.optJSONArray("tool_calls");
        if (tc != null && tc.length() > 0) {
            JSONArray cleaned = new JSONArray();
            for (int i = 0; i < tc.length(); i++) {
                JSONObject call = tc.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                cleaned.put(new JSONObject()
                        .put("id", call.optString("id", ""))
                        .put("type", "function")
                        .put("function", new JSONObject()
                                .put("name", fn == null ? "" : fn.optString("name", ""))
                                .put("arguments", fn == null ? "{}" : fn.optString("arguments", "{}"))));
            }
            out.put("tool_calls", cleaned);
        }
        String tcid = m.optString("tool_call_id", "");
        if (!tcid.isEmpty()) out.put("tool_call_id", tcid);
        return out;
    }

    static String plainText(List<JSONObject> conversation) {
        if (conversation == null || conversation.isEmpty()) return "";
        if (conversation.size() == 1) return conversation.get(0).optString("content", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < conversation.size(); i++) {
            if (i > 0) sb.append("\n\n");
            JSONObject m = conversation.get(i);
            String role = m.optString("role", "user");
            String label = "user".equals(role) ? "用户" : ("assistant".equals(role) ? "助手" : ("tool".equals(role) ? "工具" : role));
            sb.append(label).append('：').append(m.optString("content", ""));
        }
        return sb.toString();
    }

    /** 复用服务端会话时只发送 deltaStartIndex 之后的新增消息（含并行 tool 结果），并保留必要指令/工具定义。 */
    static String buildDelta(Prepared prepared, int deltaStartIndex) {
        if (prepared == null || prepared.conversation.isEmpty()) return "";
        int start = Math.max(0, Math.min(deltaStartIndex, prepared.conversation.size() - 1));
        List<JSONObject> deltaMsgs = prepared.conversation.subList(start, prepared.conversation.size());
        boolean needsPreamble = prepared.toolsEnabled || prepared.structured || !prepared.instructions.isEmpty();
        if (!needsPreamble) {
            return plainText(deltaMsgs);
        }
        JSONObject deltaPayload = new JSONObject();
        JSONArray arr = new JSONArray();
        for (JSONObject m : deltaMsgs) arr.put(m);
        deltaPayload.put("messages", arr);
        if (!prepared.instructions.isEmpty()) {
            JSONArray instArr = new JSONArray();
            for (JSONObject ins : prepared.instructions) instArr.put(ins);
            deltaPayload.put("instructions", instArr);
        }
        if (prepared.toolsEnabled && prepared.tools != null) {
            deltaPayload.put("tools", prepared.tools);
            deltaPayload.put("tool_choice", prepared.toolChoice);
            deltaPayload.put("parallel_tool_calls", prepared.parallel);
        }
        if (prepared.structured && prepared.responseFormat != null) {
            deltaPayload.put("response_format", prepared.responseFormat);
        }
        return prepared.preamble + deltaPayload.toString() + prepared.suffix;
    }

    public static JSONObject upstreamBody(String botId, Prepared prepared, DoubaoWorkModels.Selected selected, JSONArray attachments) {
        return upstreamBody(botId, prepared, selected, attachments, null);
    }

    public static JSONObject upstreamBody(String botId, Prepared prepared, DoubaoWorkModels.Selected selected,
                                          JSONArray attachments, DoubaoWorkContext.Reuse reuse) {
        long nowMs = System.currentTimeMillis();
        String bot = (botId == null || botId.trim().isEmpty()) ? DoubaoWorkAuth.FALLBACK_BOT : botId.trim();
        JSONArray blocks = new JSONArray();
        if (attachments != null && attachments.length() > 0) {
            blocks.put(new JSONObject()
                    .put("block_type", 10052)
                    .put("content", new JSONObject()
                            .put("attachment_block", new JSONObject().put("attachments", attachments))
                            .put("pc_event_block", ""))
                    .put("block_id", UUID.randomUUID().toString())
                    .put("parent_id", "")
                    .put("meta_info", new JSONArray())
                    .put("extra_info", new JSONObject())
                    .put("append_fields", new JSONArray()));
        }
        String text = reuse != null ? buildDelta(prepared, reuse.deltaStartIndex) : prepared.prompt;
        if ((text == null || text.trim().isEmpty()) && prepared.images != null && !prepared.images.isEmpty()) {
            text = DEFAULT_IMAGE_PROMPT;
        }
        blocks.put(new JSONObject()
                .put("block_type", 10000)
                .put("block_id", UUID.randomUUID().toString())
                .put("parent_id", "")
                .put("content", new JSONObject()
                        .put("text_block", new JSONObject()
                                .put("text", text == null ? "" : text)
                                .put("icon_url", "")
                                .put("icon_url_dark", "")
                                .put("summary", ""))
                        .put("pc_event_block", ""))
                .put("meta_info", new JSONArray())
                .put("extra_info", new JSONObject())
                .put("append_fields", new JSONArray()));

        JSONObject extraParams = selected.entry.extraParams == null
                ? new JSONObject() : new JSONObject(selected.entry.extraParams.toString());
        String providerId = extraParams.optString("provider_id", "");

        JSONObject option = new JSONObject()
                .put("need_create_conversation", reuse == null)
                .put("send_message_scene", "")
                .put("create_time_ms", nowMs)
                .put("unique_key", UUID.randomUUID().toString())
                .put("agent_mode", selected.entry.agentMode)
                .put("need_deep_think", selected.entry.itemId)
                .put("conversation_mode", 2)
                .put("conversation_init_option", new JSONObject().put("need_ack_conversation", true))
                .put("conversation_init_ext", new JSONObject()
                        .put("model_item_key", selected.entry.key)
                        .put("mode_id", selected.entry.modeId)
                        .put("reasoning_effort", String.valueOf(selected.level)))
                .put("model_config", new JSONObject()
                        .put("model_item_key", selected.entry.key)
                        .put("model_extra_params", extraParams)
                        .put("reasoning_effort", selected.level))
                .put("aggregate_params", new JSONObject()
                        .put("conversation_mode", "2")
                        .put("mode_id", selected.entry.modeId)
                        .put("model_item_key", selected.entry.key)
                        .put("agent_mode", String.valueOf(selected.entry.agentMode))
                        .put("reasoning_effort", String.valueOf(selected.level))
                        .put("provider_id", providerId))
                .put("sse_recv_event_options", new JSONObject().put("support_chunk_delta", true))
                .put("support_lazy_fetch_stream", false)
                .put("recovery_option", new JSONObject()
                        .put("is_recovery", false)
                        .put("req_create_time_sec", nowMs / 1000L)
                        .put("append_sse_event_scene", 0))
                .put("message_from", 0)
                .put("scene_type", 0)
                .put("collect_id", "")
                .put("is_audio", false)
                .put("answer_with_suggest", false)
                .put("tts_switch", false)
                .put("click_clear_context", false)
                .put("from_suggest", false)
                .put("is_regen", false)
                .put("is_replace", false)
                .put("disable_sse_cache", false)
                .put("select_text_action", "")
                .put("start_seq", 0)
                .put("regen_query_id", new JSONArray())
                .put("edit_query_id", new JSONArray())
                .put("regen_instruction", "")
                .put("is_ai_playground", false)
                .put("is_old_user", false)
                .put("message_storage_type", 0)
                .put("related_deleted_message_ids", new JSONObject())
                .put("connector_info_list", new JSONArray());

        return new JSONObject()
                .put("client_meta", new JSONObject()
                        .put("bot_id", bot)
                        .put("conversation_id", reuse != null ? reuse.conversationId : "")
                        .put("local_conversation_id", "local_" + UUID.randomUUID().toString().replace("-", ""))
                        .put("last_section_id", "")
                        .put("last_message_index", reuse != null ? reuse.messageIndex : 0)
                        .put("local_permissions", new JSONArray()))
                .put("messages", new JSONArray().put(new JSONObject()
                        .put("local_message_id", UUID.randomUUID().toString())
                        .put("message_status", 0)
                        .put("content_block", blocks)))
                .put("option", option)
                .put("chat_ability", new JSONObject())
                .put("user_context", new JSONArray())
                .put("ext", new JSONObject()
                        .put("is_finish", "1")
                        .put("agent_mode", String.valueOf(selected.entry.agentMode))
                        .put("use_deep_think", String.valueOf(selected.entry.itemId)));
    }

    public static boolean looksLikeToolJson(String text) {
        String head = trimStart(text);
        if (head.isEmpty()) return false;
        if (head.startsWith("{") || head.startsWith("```")) return true;
        int brace = head.indexOf('{');
        if (brace > 0 && brace < 200) {
            String before = head.substring(0, brace);
            if (EXAMPLE_PUNCT_RE.matcher(before).find()) return false;
            if (SENTENCE_END_RE.matcher(before).find()) return false;
            return ACTION_VERB_RE.matcher(before).find();
        }
        return false;
    }

    public static boolean decided(String text) {
        String head = trimStart(text);
        if (head.isEmpty()) return false;
        if (head.startsWith("{")) return true;
        if (head.startsWith("`")) return head.startsWith("```");
        return true;
    }

    private static String trimStart(String text) {
        if (text == null) return "";
        int i = 0;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        return text.substring(i);
    }

    public static JSONObject decodeReply(String rawText, Prepared prepared) throws DoubaoWorkAuth.Failure {
        String text = rawText == null ? "" : rawText;
        if (!prepared.toolsEnabled) {
            return validateStructured(new JSONObject().put("role", "assistant")
                    .put("content", text.isEmpty() ? JSONObject.NULL : text), prepared, false);
        }
        JSONObject extracted = extractToolJson(text);
        if (extracted == null) {
            String trimmed = text.trim();
            if (!trimmed.startsWith("{") && !trimmed.contains("tool_calls")) {
                if (requiresTool(prepared)) {
                    throw new DoubaoWorkAuth.Failure(502, "invalid_tool_response", "豆包没有按要求返回工具调用");
                }
                return validateStructured(new JSONObject().put("role", "assistant")
                        .put("content", text.isEmpty() ? JSONObject.NULL : text), prepared, false);
            }
            JSONObject salvaged = salvageToolReply(trimmed);
            if (salvaged != null) return finishToolReply(salvaged, prepared);
            if (requiresTool(prepared)) {
                throw new DoubaoWorkAuth.Failure(502, "invalid_tool_response", "豆包的工具回复不是合法 JSON");
            }
            String recoveredText = salvageContent(trimmed);
            String finalText = !recoveredText.isEmpty() ? recoveredText : text;
            return new JSONObject().put("role", "assistant")
                    .put("content", finalText.isEmpty() ? JSONObject.NULL : finalText);
        }
        return finishToolReply(extracted, prepared);
    }

    private static boolean requiresTool(Prepared prepared) {
        return "required".equals(prepared.toolChoice) || (prepared.toolChoice instanceof JSONObject);
    }

    static JSONObject extractToolJson(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) return null;
        List<String> attempts = new ArrayList<>(3);
        Matcher fm = FENCE_RE.matcher(trimmed);
        if (fm.find()) attempts.add(fm.group(1).trim());
        attempts.add(trimmed);
        int first = trimmed.indexOf('{');
        int last = trimmed.lastIndexOf('}');
        if (first >= 0 && last > first) attempts.add(trimmed.substring(first, last + 1));
        for (String c : attempts) {
            if (c.isEmpty() || !c.startsWith("{")) continue;
            try { return new JSONObject(c); } catch (Exception ignored) {}
        }
        return null;
    }

    static String salvageContent(String text) {
        if (text == null) return "";
        Matcher m = SALVAGE_CONTENT_RE.matcher(text);
        if (!m.find()) return "";
        try {
            JSONObject wrap = new JSONObject("{\"v\":" + m.group(1) + "}");
            return wrap.optString("v", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    static JSONObject salvageToolReply(String text) {
        if (text == null) return null;
        int start = text.indexOf("tool_calls");
        if (start < 0) return null;
        int bracket = text.indexOf('[', start);
        if (bracket < 0) return null;

        List<String> items = new ArrayList<>();
        int depth = 0, itemStart = -1;
        boolean inString = false, escape = false;
        for (int i = bracket; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (escape) { escape = false; continue; }
            if (ch == '\\') { if (inString) escape = true; continue; }
            if (ch == '"') { inString = !inString; continue; }
            if (inString) continue;
            if (ch == '{') {
                if (depth == 1) itemStart = i;
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 1 && itemStart >= 0) {
                    items.add(text.substring(itemStart, i + 1));
                    itemStart = -1;
                }
                if (depth == 0) break;
            } else if (ch == '[') {
                depth++;
            } else if (ch == ']') {
                depth--;
                if (depth == 0) break;
            }
        }

        JSONArray calls = new JSONArray();
        for (String raw : items) {
            try {
                JSONObject c = new JSONObject(raw);
                String name = c.optString("name", "").trim();
                if (!name.isEmpty()) calls.put(c);
            } catch (Exception ignored) {}
        }
        if (calls.length() == 0) return null;
        return new JSONObject().put("content", salvageContent(text)).put("tool_calls", calls);
    }

    private static JSONObject finishToolReply(JSONObject reply, Prepared prepared) throws DoubaoWorkAuth.Failure {
        JSONArray calls = reply.optJSONArray("tool_calls");
        if (calls == null) calls = new JSONArray();

        Set<String> declared = new HashSet<>();
        if (prepared.tools != null) {
            for (int i = 0; i < prepared.tools.length(); i++) {
                JSONObject t = prepared.tools.optJSONObject(i);
                JSONObject fn = t == null ? null : t.optJSONObject("function");
                if (fn != null) {
                    String n = fn.optString("name", "").trim();
                    if (!n.isEmpty()) declared.add(n);
                }
            }
        }
        // 对齐 magpie-doubao-work-auth 0.5.4 (issue #27)：
        // 工具调用靠 Prompt 模拟，多轮后模型偶发漏写或拼错工具名；丢弃坏调用保留好调用，
        // 仅在 tool_choice=required 或指定工具名且过滤后无合法调用时才报错。
        JSONArray outCalls = new JSONArray();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.optJSONObject(i);
            if (c == null) continue;
            Object rawName = c.opt("name");
            String name = rawName instanceof String ? ((String) rawName).trim() : "";
            if (name.isEmpty() || !declared.contains(name)) {
                continue;
            }
            Object rawArgs = c.opt("arguments");
            String args;
            if (rawArgs instanceof String) args = (String) rawArgs;
            else if (rawArgs == null || rawArgs == JSONObject.NULL) args = "{}";
            else args = rawArgs.toString();
            outCalls.put(new JSONObject()
                    .put("id", "call_" + UUID.randomUUID().toString().replace("-", ""))
                    .put("type", "function")
                    .put("function", new JSONObject().put("name", name).put("arguments", args)));
        }

        if ("required".equals(prepared.toolChoice) && outCalls.length() == 0) {
            throw new DoubaoWorkAuth.Failure(502, "invalid_tool_response", "豆包返回的工具调用缺少有效的工具名");
        }
        if (prepared.toolChoice instanceof JSONObject) {
            JSONObject fn = ((JSONObject) prepared.toolChoice).optJSONObject("function");
            String requiredName = fn == null ? "" : fn.optString("name", "");
            boolean found = false;
            for (int i = 0; i < outCalls.length(); i++) {
                JSONObject c = outCalls.optJSONObject(i);
                JSONObject cf = c == null ? null : c.optJSONObject("function");
                if (cf != null && requiredName.equals(cf.optString("name", "").trim())) { found = true; break; }
            }
            if (!found) throw new DoubaoWorkAuth.Failure(502, "invalid_tool_response", "豆包没有返回指定的工具调用");
        }
        if (!prepared.parallel && outCalls.length() > 1) {
            throw new DoubaoWorkAuth.Failure(502, "invalid_tool_response", "豆包返回了多个工具调用");
        }

        Object rawContent = reply.opt("content");
        Object contentVal = (rawContent == null || rawContent == JSONObject.NULL) ? JSONObject.NULL : String.valueOf(rawContent);
        JSONObject message = new JSONObject().put("role", "assistant").put("content", contentVal);
        if (outCalls.length() > 0) message.put("tool_calls", outCalls);
        return validateStructured(message, prepared, outCalls.length() > 0);
    }

    private static JSONObject validateStructured(JSONObject message, Prepared prepared, boolean hasToolCalls) throws DoubaoWorkAuth.Failure {
        if (!prepared.structured || hasToolCalls) return message;
        String text = message.isNull("content") ? "" : message.optString("content", "").trim();
        if (text.startsWith("```")) {
            Matcher fm = FENCE_RE.matcher(text);
            if (fm.find()) text = fm.group(1).trim();
        }
        if (prepared.jsonObject) {
            try {
                new JSONObject(text);
                message.put("content", text);
                return message;
            } catch (Exception e) {
                throw new DoubaoWorkAuth.Failure(502, "invalid_json_response", "豆包没有返回合法 JSON 对象");
            }
        }
        try {
            if (text.startsWith("{")) new JSONObject(text);
            else if (text.startsWith("[")) new JSONArray(text);
            else throw new IllegalArgumentException("not json");
            message.put("content", text);
            return message;
        } catch (Exception e) {
            throw new DoubaoWorkAuth.Failure(502, "invalid_json_response", "豆包回复不是合法 JSON");
        }
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int cjk = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char code = text.charAt(i);
            if ((code >= 0x3040 && code <= 0x30ff) || (code >= 0x3400 && code <= 0x9fff)
                    || (code >= 0xac00 && code <= 0xd7af) || (code >= 0xf900 && code <= 0xfaff)
                    || (code >= 0xff00 && code <= 0xffef)) {
                cjk++;
            }
        }
        return (int) Math.ceil(cjk + (len - cjk) / 4.0);
    }

    public static JSONObject buildUsage(Prepared prepared, String output, JSONObject reported) {
        return buildUsage(prepared, output, reported, -1);
    }

    public static JSONObject buildUsage(Prepared prepared, String output, JSONObject reported, int sentChars) {
        int completionTokens = estimateTokens(output);
        int promptTokens;
        if (reported != null && reported.has("system_prompt") && reported.has("messages")
                && reported.opt("system_prompt") instanceof Number && reported.opt("messages") instanceof Number) {
            promptTokens = Math.max(0, reported.optInt("system_prompt", 0)
                    + reported.optInt("messages", 0)
                    + reported.optInt("skills", 0)
                    + reported.optInt("tools", 0));
        } else {
            promptTokens = estimateTokens(prepared == null ? "" : prepared.prompt);
        }
        JSONObject usage = new JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", completionTokens)
                .put("total_tokens", promptTokens + completionTokens);
        if (promptTokens > 0) {
            int cached = 0;
            int totalChars = prepared == null || prepared.prompt == null ? 0 : prepared.prompt.length();
            if (totalChars > 0 && sentChars >= 0 && sentChars < totalChars) {
                cached = Math.min(promptTokens, (int) Math.round((promptTokens * (double) (totalChars - sentChars)) / totalChars));
            }
            usage.put("prompt_tokens_details", new JSONObject().put("cached_tokens", Math.max(0, cached)));
        }
        return usage;
    }
}
