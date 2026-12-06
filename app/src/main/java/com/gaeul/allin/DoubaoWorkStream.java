package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Converts Doubao Work patch-based SSE stream into OpenAI chat.completion.chunk SSE. */
public final class DoubaoWorkStream extends InputStream {
    public interface UsageSink { void accept(JSONObject usage); }
    public interface CleanupHook { void onClose(String conversationId, boolean captchaTriggered); }
    public interface CompletionHook {
        void onClose(String conversationId, boolean completedCleanly, boolean captchaTriggered,
                     String assistantContent, int toolCallsCount);
    }

    public interface TurnCompletionHook {
        void onClose(String conversationId, boolean completed, boolean captchaTriggered, JSONObject assistant);
    }

    private static final int FRAME_LIMIT = 1024 * 1024;
    private static final int TOTAL_LIMIT = 12 * 1024 * 1024;

    private static final class BlockState {
        String blockId;
        String parentId = "";
        int blockType = 10000;
        String text = "";
    }

    private static final class DeltaPiece {
        final String content;
        final String reasoning;
        DeltaPiece(String content, String reasoning) { this.content = content; this.reasoning = reasoning; }
    }

    private static final int MODE_UNDECIDED = 0;
    private static final int MODE_STREAM_TEXT = 1;
    private static final int MODE_BUFFER_TOOL = 2;

    private final Reader reader;
    private final DoubaoWorkProtocol.Prepared prepared;
    private final RequestContext request;
    private final UsageSink usageSink;
    private final CleanupHook cleanupHook;
    private final CompletionHook completionHook;
    private final TurnCompletionHook turnCompletionHook;
    private final String localConversationId;
    private final String expectedConversationId;
    private final int sentChars;
    private final String chunkId;
    private final long created;
    private final String modelName;

    private final Map<String, BlockState> blocks = new HashMap<>();
    private final ArrayDeque<DeltaPiece> pieceQueue = new ArrayDeque<>();
    private String lastChunkMessageId;
    private JSONObject lastChunkBlock;

    private int mode;
    private final StringBuilder pendingContent = new StringBuilder();
    private final StringBuilder totalOutput = new StringBuilder();
    private final StringBuilder assistantContent = new StringBuilder();
    private JSONArray finalToolCalls;
    private JSONObject finalAssistant;
    private volatile boolean drained;
    private JSONObject reportedUsage;
    private JSONObject finalUsage;
    private volatile String conversationId = "";
    private volatile boolean captchaTriggered;
    private boolean sentRole;
    private boolean upstreamFinished;
    private boolean producedAny;
    private boolean done;
    private final AtomicBoolean closed = new AtomicBoolean();
    private int totalRead;
    private int held = -1;
    private int frameSize;
    private int skipped;

    private byte[] pending = new byte[0];
    private int offset;

    public DoubaoWorkStream(InputStream upstream, DoubaoWorkProtocol.Prepared prepared, String modelName,
                            RequestContext request, UsageSink usageSink, CleanupHook cleanupHook) {
        this(upstream, prepared, modelName, request, usageSink, cleanupHook, null, null, -1, null, null);
    }

    public DoubaoWorkStream(InputStream upstream, DoubaoWorkProtocol.Prepared prepared, String modelName,
                            RequestContext request, UsageSink usageSink, CompletionHook completionHook, int sentChars) {
        this(upstream, prepared, modelName, request, usageSink, null, completionHook, null, sentChars, null, null);
    }

    public DoubaoWorkStream(InputStream upstream, DoubaoWorkProtocol.Prepared prepared, String modelName,
                            RequestContext request, UsageSink usageSink, TurnCompletionHook hook, int sentChars,
                            String localConversationId, String expectedConversationId) {
        this(upstream, prepared, modelName, request, usageSink, null, null, hook, sentChars,
                localConversationId, expectedConversationId);
    }

    private DoubaoWorkStream(InputStream upstream, DoubaoWorkProtocol.Prepared prepared, String modelName,
                             RequestContext request, UsageSink usageSink, CleanupHook cleanupHook,
                             CompletionHook completionHook, TurnCompletionHook turnCompletionHook, int sentChars,
                             String localConversationId, String expectedConversationId) {
        if (upstream == null) throw new IllegalArgumentException("upstream");
        this.reader = new InputStreamReader(upstream, StandardCharsets.UTF_8);
        this.prepared = prepared;
        this.request = request;
        this.usageSink = usageSink;
        this.cleanupHook = cleanupHook;
        this.completionHook = completionHook;
        this.turnCompletionHook = turnCompletionHook;
        this.localConversationId = localConversationId;
        this.expectedConversationId = expectedConversationId;
        this.sentChars = sentChars;
        this.chunkId = "chatcmpl-" + UUID.randomUUID().toString();
        this.created = System.currentTimeMillis() / 1000L;
        this.modelName = (modelName == null || modelName.isEmpty()) ? prepared.model : modelName;
        this.mode = (prepared.toolsEnabled || prepared.structured) ? MODE_UNDECIDED : MODE_STREAM_TEXT;
    }

    private void check() throws IOException {
        if (closed.get()) throw new IOException("流已关闭");
        if (request != null) request.check();
    }

    private int nextChar() throws IOException {
        if (held >= 0) { int c = held; held = -1; return c; }
        int c = reader.read();
        if (c >= 0 && ++totalRead > TOTAL_LIMIT) {
            throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包上游流超过大小限制");
        }
        return c;
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            if ((frameSize & 4095) == 0) check();
            int c = nextChar();
            if (c < 0) return sb.length() == 0 ? null : sb.toString();
            if (++frameSize > FRAME_LIMIT) throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包事件帧超过大小限制");
            if (c == '\n') return sb.toString();
            if (c == '\r') {
                int n = nextChar();
                if (n >= 0 && n != '\n') held = n;
                else if (n == '\n' && ++frameSize > FRAME_LIMIT) throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包事件帧超过大小限制");
                return sb.toString();
            }
            sb.append((char) c);
        }
    }

    private boolean readNextUpstreamEvent() throws IOException {
        if (upstreamFinished) return false;
        while (true) {
            check();
            frameSize = 0;
            String eventName = "message";
            StringBuilder data = new StringBuilder();
            boolean hasData = false;
            boolean eof = false;
            while (true) {
                String line = readLine();
                if (line == null) { eof = true; break; }
                if (line.isEmpty()) break;
                if (line.charAt(0) == ':') continue;
                if (line.startsWith("event:")) eventName = line.substring(6).trim();
                else if (line.startsWith("data:")) {
                    if (hasData) data.append('\n');
                    data.append(line.substring(5).trim());
                    hasData = true;
                }
            }
            if (!hasData) {
                if (eof) {
                    if (!upstreamFinished) {
                        throw new DoubaoWorkAuth.Failure(502, "incomplete_stream", "豆包事件流提前结束");
                    }
                    return false;
                }
                skipped += frameSize;
                if (skipped > TOTAL_LIMIT) throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包流缺少有效数据");
                continue;
            }
            skipped = 0;
            String rawData = data.toString();
            if ("gateway-error".equals(eventName)) {
                DoubaoWorkAuth.Failure f = DoubaoWorkAuth.mapUpstreamError(safeJson(rawData), 502);
                if (f.captchaRequired) captchaTriggered = true;
                throw f;
            }
            JSONObject obj = safeJson(rawData);

            JSONObject errDetails = obj.optJSONObject("error_details");
            if ("STREAM_ERROR".equals(eventName)
                    || obj.optLong("error_code", 0) != 0
                    || (errDetails != null && errDetails.optBoolean("has_error", false))) {
                DoubaoWorkAuth.Failure f = DoubaoWorkAuth.mapUpstreamError(obj, 502);
                if (f.captchaRequired) captchaTriggered = true;
                throw f;
            }
            if ("SSE_ACK".equals(eventName)) {
                JSONObject meta = obj.optJSONObject("ack_client_meta");
                String cid = meta == null ? "" : meta.optString("conversation_id", "").trim();
                if (localConversationId != null && (meta == null
                        || !localConversationId.equals(meta.optString("local_conversation_id"))
                        || !cid.matches("[1-9][0-9]{0,39}")
                        || (expectedConversationId != null && !expectedConversationId.equals(cid)))) {
                    throw new DoubaoWorkAuth.Failure(502, "conversation_ownership_error", "豆包会话确认与请求不匹配");
                }
                if (cid.matches("[1-9][0-9]{0,39}")) {
                    if (!conversationId.isEmpty() && !conversationId.equals(cid)) {
                        throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包会话确认发生变化");
                    }
                    conversationId = cid;
                }
                continue;
            }
            if ("SSE_REPLY_END".equals(eventName) && obj.optInt("end_type", 0) == 3) {
                upstreamFinished = true;
                if (!producedAny) throw new DoubaoWorkAuth.Failure(502, "empty_stream", "豆包事件流没有回复正文");
                return false;
            }
            if ("FULL_MSG_NOTIFY".equals(eventName)) {
                JSONObject msg = obj.optJSONObject("message");
                if (msg != null && msg.optInt("user_type", 0) == 2) {
                    applyBlocks(msg.optString("message_id", ""), blocksOf(msg), 2);
                }
            } else if ("STREAM_MSG_NOTIFY".equals(eventName)) {
                JSONObject meta = obj.optJSONObject("meta");
                String mid = meta == null ? "" : meta.optString("message_id", "");
                applyBlocks(mid, blocksOf(obj.opt("content")), 2);
            } else if ("STREAM_CHUNK".equals(eventName)) {
                String mid = obj.optString("message_id", "");
                JSONArray patches = obj.optJSONArray("patch_op");
                if (patches != null) {
                    for (int i = 0; i < patches.length(); i++) {
                        JSONObject patch = patches.optJSONObject(i);
                        if (patch == null) continue;
                        int patchObj = patch.optInt("patch_object", 0);
                        JSONObject val = patch.optJSONObject("patch_value");
                        if (patchObj == 50) {
                            JSONObject ext = val == null ? null : val.optJSONObject("ext");
                            String rawUsage = ext == null ? "" : ext.optString("context_window_usage", "");
                            if (!rawUsage.isEmpty()) {
                                try { reportedUsage = new JSONObject(rawUsage); } catch (Exception ignored) {}
                            }
                            continue;
                        }
                        if (patchObj != 1 || val == null) continue;
                        JSONArray cb = val.optJSONArray("content_block");
                        int patchType = patch.optInt("patch_type", 2);
                        applyBlocks(mid, cb, patchType);
                        if (cb != null && cb.length() == 1 && cb.optJSONObject(0) != null) {
                            lastChunkMessageId = mid;
                            lastChunkBlock = cb.optJSONObject(0);
                        }
                    }
                }
            } else if ("CHUNK_DELTA".equals(eventName)) {
                JSONObject lc = lastChunkBlock == null ? null : lastChunkBlock.optJSONObject("content");
                if (lastChunkBlock == null || lc == null || lc.optJSONObject("text_block") == null) {
                    throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包增量缺少文本块上下文");
                }
                JSONObject synth = new JSONObject(lastChunkBlock.toString());
                synth.put("patch_type", 1);
                synth.put("content", new JSONObject().put("text_block", obj));
                applyBlocks(lastChunkMessageId, new JSONArray().put(synth), 1);
            }
            if (!pieceQueue.isEmpty()) return true;
            if (eof) {
                if (!upstreamFinished) throw new DoubaoWorkAuth.Failure(502, "incomplete_stream", "豆包事件流提前结束");
                return false;
            }
        }
    }

    private static JSONArray blocksOf(Object holder) {
        if (holder instanceof JSONObject) {
            JSONObject obj = (JSONObject) holder;
            JSONArray cb = obj.optJSONArray("content_block");
            if (cb != null) return cb;
            Object raw = obj.opt("content");
            if (raw != null && raw != JSONObject.NULL) return blocksOf(raw);
            return new JSONArray();
        }
        if (holder instanceof JSONArray) return (JSONArray) holder;
        if (holder instanceof String) {
            String raw = (String) holder;
            String trimmed = raw.trim();
            if (trimmed.startsWith("[")) {
                try { return new JSONArray(trimmed); } catch (Exception ignored) {}
            }
            if (!trimmed.isEmpty()) {
                return new JSONArray().put(new JSONObject()
                        .put("block_id", "plain_text")
                        .put("content", new JSONObject().put("text_block", new JSONObject().put("text", raw))));
            }
        }
        return new JSONArray();
    }

    private void applyBlocks(String messageId, JSONArray updates, int defaultOp) throws DoubaoWorkAuth.Failure {
        if (updates == null) return;
        for (int i = 0; i < updates.length(); i++) {
            JSONObject block = updates.optJSONObject(i);
            if (block == null) continue;
            String blockId = block.optString("block_id", "");
            if (blockId.isEmpty()) throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包内容块缺少标识");
            String key = (messageId == null ? "" : messageId) + ":" + blockId;
            BlockState state = blocks.get(key);
            int type = block.has("patch_type") ? block.optInt("patch_type", defaultOp) : defaultOp;
            if (type == 3 || block.optBoolean("is_deleted", false)) {
                if (state != null && !state.text.isEmpty()) {
                    throw new DoubaoWorkAuth.Failure(502, "replaced_stream", "豆包撤回了已发送的内容");
                }
                blocks.remove(key);
                continue;
            }
            if (type != 1 && type != 2) {
                throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "未知的内容块操作 " + type);
            }
            if (state == null) {
                state = new BlockState();
                state.blockId = blockId;
                blocks.put(key, state);
            }
            if (block.has("block_type")) state.blockType = block.optInt("block_type", state.blockType);
            if (block.has("parent_id")) state.parentId = block.optString("parent_id", state.parentId);

            JSONObject content = block.optJSONObject("content");
            JSONObject textBlock = content == null ? null : content.optJSONObject("text_block");
            if (textBlock == null || !textBlock.has("text") || textBlock.isNull("text")) continue;
            Object rawText = textBlock.opt("text");
            if (!(rawText instanceof String)) {
                throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包文本字段类型发生变化");
            }
            String incoming = (String) rawText;
            String next = (type == 1) ? (state.text + incoming) : incoming;
            if (!next.startsWith(state.text)) {
                throw new DoubaoWorkAuth.Failure(502, "replaced_stream", "豆包改写了已发送的内容");
            }
            String delta = next.substring(state.text.length());
            state.text = next;
            if (delta.isEmpty()) continue;

            boolean reasoning = state.blockType == 10040;
            String pid = state.parentId;
            Set<String> seen = new HashSet<>();
            while (pid != null && !pid.isEmpty()) {
                if (!seen.add(pid)) throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包内容块父级成环");
                BlockState parent = blocks.get((messageId == null ? "" : messageId) + ":" + pid);
                if (parent == null) break;
                if (parent.blockType == 10040) reasoning = true;
                pid = parent.parentId;
            }
            producedAny = true;
            pieceQueue.addLast(reasoning ? new DeltaPiece(null, delta) : new DeltaPiece(delta, null));
        }
    }

    private void emitChunk(ByteArrayOutputStream out, JSONObject delta, String finishReason, JSONObject usage) throws IOException {
        JSONObject choice = new JSONObject()
                .put("index", 0)
                .put("delta", delta)
                .put("finish_reason", finishReason == null ? JSONObject.NULL : finishReason);
        JSONObject chunk = new JSONObject()
                .put("id", chunkId)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", modelName)
                .put("choices", new JSONArray().put(choice));
        if (usage != null) chunk.put("usage", usage);
        byte[] bytes = ("data: " + chunk.toString() + "\n\n").getBytes(StandardCharsets.UTF_8);
        if (out.size() + bytes.length > TOTAL_LIMIT) throw new DoubaoWorkAuth.Failure(502, "invalid_stream", "豆包输出超过大小限制");
        out.write(bytes);
    }

    private void emitDone(ByteArrayOutputStream out, String finishReason) throws IOException {
        finalUsage = DoubaoWorkProtocol.buildUsage(prepared, totalOutput.toString(), reportedUsage, sentChars);
        if (usageSink != null) usageSink.accept(finalUsage);
        emitChunk(out, new JSONObject(), finishReason, finalUsage);
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        finalAssistant = new JSONObject().put("role", "assistant").put("content", assistantContent.toString());
        if (finalToolCalls != null) finalAssistant.put("tool_calls", finalToolCalls);
        done = true;
    }

    private void fill() throws IOException {
        while (!done && offset == pending.length) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (mode == MODE_UNDECIDED) {
                while (pieceQueue.isEmpty() && readNextUpstreamEvent()) { /* fill queue */ }
                while (!pieceQueue.isEmpty()) {
                    DeltaPiece p = pieceQueue.removeFirst();
                    if (p.reasoning != null) {
                        totalOutput.append(p.reasoning);
                        JSONObject d = new JSONObject().put("reasoning_content", p.reasoning);
                        if (!sentRole) { d.put("role", "assistant"); sentRole = true; }
                        emitChunk(out, d, null, null);
                    } else if (p.content != null) {
                        pendingContent.append(p.content);
                        if (DoubaoWorkProtocol.decided(pendingContent.toString())) break;
                    }
                }
                if (DoubaoWorkProtocol.decided(pendingContent.toString())) {
                    String head = pendingContent.toString();
                    mode = (prepared.structured || DoubaoWorkProtocol.looksLikeToolJson(head))
                            ? MODE_BUFFER_TOOL : MODE_STREAM_TEXT;
                    if (mode == MODE_STREAM_TEXT) {
                        totalOutput.append(head);
                        assistantContent.append(head);
                        JSONObject d = new JSONObject().put("content", head);
                        if (!sentRole) { d.put("role", "assistant"); sentRole = true; }
                        emitChunk(out, d, null, null);
                        pendingContent.setLength(0);
                    }
                } else if (upstreamFinished) {
                    mode = MODE_BUFFER_TOOL;
                }
            } else if (mode == MODE_STREAM_TEXT) {
                if (pieceQueue.isEmpty()) readNextUpstreamEvent();
                if (!pieceQueue.isEmpty()) {
                    while (!pieceQueue.isEmpty()) {
                        DeltaPiece p = pieceQueue.removeFirst();
                        JSONObject d = new JSONObject();
                        if (!sentRole) { d.put("role", "assistant"); sentRole = true; }
                        if (p.reasoning != null) {
                            totalOutput.append(p.reasoning);
                            d.put("reasoning_content", p.reasoning);
                        } else if (p.content != null) {
                            totalOutput.append(p.content);
                            assistantContent.append(p.content);
                            d.put("content", p.content);
                        }
                        emitChunk(out, d, null, null);
                    }
                } else if (upstreamFinished) {
                    emitDone(out, "stop");
                }
            } else { // MODE_BUFFER_TOOL
                while (true) {
                    while (!pieceQueue.isEmpty()) {
                        DeltaPiece p = pieceQueue.removeFirst();
                        if (p.reasoning != null) {
                            totalOutput.append(p.reasoning);
                            JSONObject d = new JSONObject().put("reasoning_content", p.reasoning);
                            if (!sentRole) { d.put("role", "assistant"); sentRole = true; }
                            emitChunk(out, d, null, null);
                        } else if (p.content != null) {
                            pendingContent.append(p.content);
                        }
                    }
                    if (out.size() > 0) break; // Stream reasoning chunks immediately while buffering tool JSON!
                    if (upstreamFinished) {
                        String raw = pendingContent.toString();
                        totalOutput.append(raw);
                        JSONObject message = DoubaoWorkProtocol.decodeReply(raw, prepared);
                        JSONObject delta = new JSONObject();
                        if (!sentRole) { delta.put("role", "assistant"); sentRole = true; }
                        if (!message.isNull("content")) {
                            String c = message.optString("content", "");
                            if (!c.isEmpty()) {
                                delta.put("content", c);
                                assistantContent.append(c);
                            }
                        }
                        JSONArray calls = message.optJSONArray("tool_calls");
                        boolean hasTools = calls != null && calls.length() > 0;
                        if (hasTools) {
                            finalToolCalls = calls;
                            JSONArray indexed = new JSONArray();
                            for (int i = 0; i < calls.length(); i++) {
                                JSONObject c = new JSONObject(calls.getJSONObject(i).toString());
                                c.put("index", i);
                                indexed.put(c);
                            }
                            delta.put("tool_calls", indexed);
                        }
                        if (delta.has("content") || delta.has("tool_calls")) emitChunk(out, delta, null, null);
                        emitDone(out, hasTools ? "tool_calls" : "stop");
                        break;
                    }
                    readNextUpstreamEvent();
                }
            }
            pending = out.toByteArray();
            offset = 0;
        }
    }

    public void prime() throws IOException {
        if (closed.get()) throw new IOException("流已关闭");
        fill();
    }

    public String conversationId() { return conversationId; }
    public boolean captchaTriggered() { return captchaTriggered; }
    public JSONObject finalUsage() { return finalUsage; }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        if (b == null) throw new NullPointerException();
        if (off < 0 || len < 0 || off > b.length - len) throw new IndexOutOfBoundsException();
        if (len == 0) return 0;
        if (closed.get()) throw new IOException("流已关闭");
        fill();
        if (offset == pending.length) return -1;
        int n = Math.min(len, pending.length - offset);
        System.arraycopy(pending, offset, b, off, n);
        offset += n;
        if (done && offset == pending.length) drained = true;
        return n;
    }

    @Override public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        try {
            reader.close();
        } finally {
            boolean complete = drained && !captchaTriggered;
            JSONObject assistant = complete ? finalAssistant : null;
            if (turnCompletionHook != null) {
                try { turnCompletionHook.onClose(conversationId, complete, captchaTriggered, assistant); }
                catch (Throwable ignored) {}
            } else if (completionHook != null) {
                try {
                    JSONArray calls = assistant == null ? null : assistant.optJSONArray("tool_calls");
                    completionHook.onClose(conversationId, complete, captchaTriggered,
                            assistant == null ? "" : assistant.optString("content", ""), calls == null ? 0 : calls.length());
                } catch (Throwable ignored) {}
            } else if (cleanupHook != null) {
                try { cleanupHook.onClose(conversationId, captchaTriggered); } catch (Throwable ignored) {}
            }
        }
    }

    public JSONObject aggregate() throws Exception {
        BoundedSseReader r = new BoundedSseReader(new InputStreamReader(this, StandardCharsets.UTF_8));
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        JSONArray calls = new JSONArray();
        JSONObject first = null;
        String finish = "stop";
        int total = 0;
        String line;
        try {
            while ((line = r.readLine()) != null) {
                total += line.getBytes(StandardCharsets.UTF_8).length + 1;
                if (total > TOTAL_LIMIT) throw new IOException("豆包聚合响应超过大小限制");
                if (!line.startsWith("data: ") || "data: [DONE]".equals(line)) continue;
                JSONObject chunk = new JSONObject(line.substring(6));
                if (first == null) first = chunk;
                JSONArray choices = chunk.optJSONArray("choices");
                if (choices == null || choices.length() == 0) continue;
                JSONObject choice = choices.getJSONObject(0);
                JSONObject delta = choice.optJSONObject("delta");
                if (delta != null) {
                    content.append(delta.optString("content", ""));
                    reasoning.append(delta.optString("reasoning_content", ""));
                    JSONArray a = delta.optJSONArray("tool_calls");
                    if (a != null) {
                        for (int i = 0; i < a.length(); i++) {
                            JSONObject c = new JSONObject(a.getJSONObject(i).toString());
                            c.remove("index");
                            calls.put(c);
                        }
                    }
                }
                if (!choice.isNull("finish_reason")) finish = choice.optString("finish_reason", finish);
            }
        } finally {
            r.releaseBudget();
        }
        if (first == null) throw new DoubaoWorkAuth.Failure(502, "empty_stream", "豆包响应为空");
        JSONObject message = new JSONObject()
                .put("role", "assistant")
                .put("content", content.length() == 0 ? JSONObject.NULL : content.toString());
        if (reasoning.length() > 0) message.put("reasoning_content", reasoning.toString());
        if (calls.length() > 0) message.put("tool_calls", calls);
        JSONObject result = new JSONObject()
                .put("id", first.get("id"))
                .put("object", "chat.completion")
                .put("created", first.get("created"))
                .put("model", first.get("model"))
                .put("choices", new JSONArray().put(new JSONObject()
                        .put("index", 0)
                        .put("message", message)
                        .put("finish_reason", finish)));
        if (finalUsage != null) result.put("usage", finalUsage);
        return result;
    }

    private static JSONObject safeJson(String text) {
        if (text == null || text.trim().isEmpty()) return new JSONObject();
        try { return new JSONObject(text); }
        catch (Exception ignored) { return new JSONObject().put("message", text.length() > 300 ? text.substring(0, 300) : text); }
    }
}
