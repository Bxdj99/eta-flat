package io.github.mangi.eta.agent.plugin.connector

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.agent.plugin.model.PluginAuthType

@Immutable
internal data class BuiltinConnectorTemplate(
    val id: String,
    val name: String,
    val description: String,
    val authType: PluginAuthType,
    val badgeText: String,
    val toolNames: List<String>,
    val files: Map<String, String>,
    val version: String = "1.0.0",
)

/**
 * 内置一键启用连接器模板：安装时复用标准插件校验与注册链路，支持受控网页登录态与加密 Token 凭据。
 */
internal object BuiltinConnectors {
    val all: List<BuiltinConnectorTemplate> by lazy {
        listOf(
            pixivConnector(),
            githubConnector(),
            xiaohongshuConnector(),
            bilibiliConnector(),
        )
    }

    fun findById(id: String): BuiltinConnectorTemplate? = all.firstOrNull { it.id == id }

    private fun pixivConnector(): BuiltinConnectorTemplate {
        val manifest = """
            {
              "schema_version": 1,
              "id": "com.eta.connector.pixiv",
              "name": "Pixiv 插画",
              "description": "使用已登录的 Pixiv 会话检索热门插画、读取画师作品并下载高清原图。",
              "version": "1.0.0",
              "author": "Eta Flat",
              "category": "connector",
              "builtin": true,
              "entry": "main.js",
              "permissions": ["network", "fs", "tools.register", "auth"],
              "auth": {
                "type": "web_login",
                "login_url": "https://accounts.pixiv.net/login",
                "cookie_domains": ["pixiv.net", "www.pixiv.net", "pximg.net", "i.pximg.net"],
                "check_cookie": "PHPSESSID",
                "hint": "请在内置浏览器登录 Pixiv 账号，登录态仅在本机用于插画检索与原图下载。"
              }
            }
        """.trimIndent()

        val mainJs = """
            function stripHtml(text) {
              return String(text || "").replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim();
            }

            Eta.tools.register({
              name: "pixiv_search",
              description: "在已登录的 Pixiv 中检索插画作品，返回标题、画师、直链、缩略图、防盗链 Referer 与作品链接。可配合 eta-gallery（layout: stack）展示。",
              parameters: {
                type: "object",
                properties: {
                  query: { type: "string", description: "搜索关键词，如 初音ミク、Suzuran" },
                  limit: { type: "integer", description: "返回数量，1..12，默认 8" },
                  page: { type: "integer", description: "页码，默认 1" }
                },
                required: ["query"]
              }
            }, function (args) {
              var query = String((args && args.query) || "").trim();
              if (!query) return { ok: false, error: "缺少搜索关键词 query" };
              var limit = Math.max(1, Math.min(12, Number((args && args.limit) || 8) || 8));
              var page = Math.max(1, Number((args && args.page) || 1) || 1);
              var url = "https://www.pixiv.net/ajax/search/artworks/" +
                encodeURIComponent(query) +
                "?word=" + encodeURIComponent(query) +
                "&order=date_d&mode=all&p=" + page + "&s_mode=s_tag&type=all";
              var resp = Eta.http.request({
                method: "GET",
                url: url,
                useAuth: true,
                headers: {
                  "Referer": "https://www.pixiv.net/",
                  "Accept": "application/json"
                }
              });
              if (!resp || !resp.ok) {
                return {
                  ok: false,
                  connected: Eta.auth.isConnected(),
                  status: resp ? resp.status : 0,
                  error: "Pixiv 接口请求失败，请确认已在连接器中完成登录"
                };
              }
              var parsed = JSON.parse(resp.body);
              var list = (parsed && parsed.body && parsed.body.illustManga && parsed.body.illustManga.data) || [];
              var items = [];
              for (var i = 0; i < list.length && items.length < limit; i += 1) {
                var item = list[i];
                if (!item || !item.id) continue;
                var thumb = String(item.url || "").replace("http://", "https://");
                var regular = thumb
                  .replace("/c/250x250_80_a2/img-master/", "/img-master/")
                  .replace("/c/240x240/img-master/", "/img-master/");
                items.push({
                  id: String(item.id),
                  title: stripHtml(item.title || ("Pixiv #" + item.id)),
                  author: String(item.userName || ""),
                  url: regular || thumb,
                  fallback_url: thumb,
                  referer: "https://www.pixiv.net/",
                  source_url: "https://www.pixiv.net/artworks/" + item.id,
                  meta: item.bookmarkData ? "已收藏" : (item.width && item.height ? (item.width + "x" + item.height) : "Pixiv")
                });
              }
              return {
                ok: true,
                connected: Eta.auth.isConnected(),
                count: items.length,
                items: items
              };
            });

            Eta.tools.register({
              name: "pixiv_download",
              description: "下载 Pixiv 插画到插件私有目录（携带防盗链 Referer 与登录态）。支持传 illust_id 或直链 url。",
              parameters: {
                type: "object",
                properties: {
                  illust_id: { type: "string", description: "Pixiv 作品 ID（与 url 二选一）" },
                  url: { type: "string", description: "i.pximg.net 图片直链（与 illust_id 二选一）" },
                  page: { type: "integer", description: "多图作品页索引，从 0 开始，默认 0" }
                }
              }
            }, function (args) {
              var directUrl = String((args && args.url) || "").trim();
              var illustId = String((args && args.illust_id) || "").trim();
              var pageIdx = Math.max(0, Number((args && args.page) || 0) || 0);
              if (!directUrl && !illustId) {
                return { ok: false, error: "请提供 illust_id 或 url" };
              }
              if (!directUrl && illustId) {
                var pagesResp = Eta.http.request({
                  method: "GET",
                  url: "https://www.pixiv.net/ajax/illust/" + encodeURIComponent(illustId) + "/pages",
                  useAuth: true,
                  headers: {
                    "Referer": "https://www.pixiv.net/artworks/" + illustId,
                    "Accept": "application/json"
                  }
                });
                if (!pagesResp || !pagesResp.ok) {
                  return { ok: false, status: pagesResp ? pagesResp.status : 0, error: "读取作品原图地址失败，请检查登录态" };
                }
                var pagesJson = JSON.parse(pagesResp.body);
                var pages = (pagesJson && pagesJson.body) || [];
                var target = pages[pageIdx] || pages[0];
                if (!target || !target.urls) {
                  return { ok: false, error: "未找到对应页的图片链接" };
                }
                directUrl = String(target.urls.original || target.urls.regular || target.urls.small || "");
              }
              if (!directUrl) return { ok: false, error: "未能解析有效图片地址" };
              var extMatch = directUrl.match(/\.(png|jpg|jpeg|webp)(?:[?#]|$)/i);
              var ext = extMatch ? extMatch[1].toLowerCase() : "jpg";
              var safeId = (illustId || "img").replace(/[^A-Za-z0-9_-]/g, "_");
              var relPath = "downloads/pixiv_" + safeId + "_p" + pageIdx + "." + ext;
              return Eta.http.download({
                url: directUrl,
                path: relPath,
                useAuth: true,
                headers: { "Referer": "https://www.pixiv.net/" }
              });
            });
        """.trimIndent()

        return BuiltinConnectorTemplate(
            id = "com.eta.connector.pixiv",
            name = "Pixiv 插画",
            description = "使用内置浏览器登录后按热度检索插画、读取画师与保存原图",
            authType = PluginAuthType.WEB_LOGIN,
            badgeText = "网页登录态",
            toolNames = listOf("pixiv_search", "pixiv_download"),
            files = mapOf("manifest.json" to manifest, "main.js" to mainJs),
        )
    }

    private fun githubConnector(): BuiltinConnectorTemplate {
        val manifest = """
            {
              "schema_version": 1,
              "id": "com.eta.connector.github",
              "name": "GitHub",
              "description": "搜索仓库、查看 Issue 详情与读取代码仓库文件（支持 Personal Access Token 私有库与高配额）。",
              "version": "1.0.0",
              "author": "Eta Flat",
              "category": "connector",
              "builtin": true,
              "entry": "main.js",
              "permissions": ["network", "tools.register", "auth"],
              "auth": {
                "type": "token",
                "hint": "在连接器详情填写 GitHub Personal Access Token（可访问私有仓库并提升 API 限额）。未填写时也可访问公开仓库。",
                "fields": [
                  {
                    "key": "token",
                    "label": "Personal Access Token",
                    "placeholder": "ghp_... 或 github_pat_...",
                    "secret": true,
                    "required": true
                  }
                ]
              }
            }
        """.trimIndent()

        val mainJs = """
            function githubHeaders(accept) {
              var headers = {
                "Accept": accept || "application/vnd.github+json",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "EtaFlat-GitHub-Connector/1.0"
              };
              var token = Eta.auth.getField("token");
              if (token) {
                headers["Authorization"] = "Bearer " + token;
              }
              return headers;
            }

            Eta.tools.register({
              name: "github_search_repos",
              description: "搜索 GitHub 仓库，返回仓库全名、Star 数、语言、简介与链接。",
              parameters: {
                type: "object",
                properties: {
                  query: { type: "string", description: "检索表达式，如 compose android topic:ai" },
                  limit: { type: "integer", description: "返回条数 1..10，默认 6" }
                },
                required: ["query"]
              }
            }, function (args) {
              var q = String((args && args.query) || "").trim();
              if (!q) return { ok: false, error: "缺少 query" };
              var limit = Math.max(1, Math.min(10, Number((args && args.limit) || 6) || 6));
              var resp = Eta.http.request({
                method: "GET",
                url: "https://api.github.com/search/repositories?q=" + encodeURIComponent(q) + "&per_page=" + limit,
                headers: githubHeaders()
              });
              if (!resp || !resp.ok) {
                return { ok: false, status: resp ? resp.status : 0, body: resp ? String(resp.body || "").slice(0, 400) : "" };
              }
              var data = JSON.parse(resp.body);
              var items = (data && data.items) || [];
              var out = [];
              for (var i = 0; i < items.length; i += 1) {
                var r = items[i];
                out.push({
                  full_name: r.full_name,
                  description: r.description || "",
                  stars: r.stargazers_count || 0,
                  language: r.language || "",
                  url: r.html_url
                });
              }
              return { ok: true, connected: Eta.auth.isConnected(), total_count: data.total_count || out.length, items: out };
            });

            Eta.tools.register({
              name: "github_get_issue",
              description: "获取指定 GitHub 仓库的 Issue 标题、状态、作者、标签与正文。",
              parameters: {
                type: "object",
                properties: {
                  owner: { type: "string", description: "仓库所有者或组织" },
                  repo: { type: "string", description: "仓库名称" },
                  issue_number: { type: "integer", description: "Issue 编号" }
                },
                required: ["owner", "repo", "issue_number"]
              }
            }, function (args) {
              var owner = encodeURIComponent(String((args && args.owner) || "").trim());
              var repo = encodeURIComponent(String((args && args.repo) || "").trim());
              var num = Number((args && args.issue_number) || 0);
              if (!owner || !repo || !num) return { ok: false, error: "参数 owner/repo/issue_number 不完整" };
              var resp = Eta.http.request({
                method: "GET",
                url: "https://api.github.com/repos/" + owner + "/" + repo + "/issues/" + num,
                headers: githubHeaders()
              });
              if (!resp || !resp.ok) {
                return { ok: false, status: resp ? resp.status : 0, error: "读取 Issue 失败" };
              }
              var d = JSON.parse(resp.body);
              return {
                ok: true,
                number: d.number,
                title: d.title,
                state: d.state,
                author: d.user ? d.user.login : "",
                url: d.html_url,
                body: String(d.body || "").slice(0, 12000)
              };
            });

            Eta.tools.register({
              name: "github_read_file",
              description: "读取指定 GitHub 仓库中的文本文件内容（截断至 20000 字符）。",
              parameters: {
                type: "object",
                properties: {
                  owner: { type: "string", description: "仓库所有者" },
                  repo: { type: "string", description: "仓库名称" },
                  path: { type: "string", description: "仓库内文件路径，如 README.md" },
                  ref: { type: "string", description: "可选分支或提交 SHA" }
                },
                required: ["owner", "repo", "path"]
              }
            }, function (args) {
              var owner = encodeURIComponent(String((args && args.owner) || "").trim());
              var repo = encodeURIComponent(String((args && args.repo) || "").trim());
              var rawPath = String((args && args.path) || "").replace(/^\/+/, "");
              if (!owner || !repo || !rawPath) return { ok: false, error: "缺少 owner/repo/path" };
              var parts = rawPath.split("/");
              var encodedParts = [];
              for (var i = 0; i < parts.length; i += 1) {
                if (parts[i]) encodedParts.push(encodeURIComponent(parts[i]));
              }
              var path = encodedParts.join("/");
              var ref = String((args && args.ref) || "").trim();
              var url = "https://api.github.com/repos/" + owner + "/" + repo + "/contents/" + path;
              if (ref) url += "?ref=" + encodeURIComponent(ref);
              var resp = Eta.http.request({
                method: "GET",
                url: url,
                headers: githubHeaders("application/vnd.github.raw+json")
              });
              if (!resp || !resp.ok) {
                return { ok: false, status: resp ? resp.status : 0, error: "读取文件失败" };
              }
              return { ok: true, path: path, content: String(resp.body || "").slice(0, 20000) };
            });
        """.trimIndent()

        return BuiltinConnectorTemplate(
            id = "com.eta.connector.github",
            name = "GitHub",
            description = "检索仓库、查看 Issue 与读取代码文件，支持加密保存访问 Token",
            authType = PluginAuthType.TOKEN,
            badgeText = "API Token",
            toolNames = listOf("github_search_repos", "github_get_issue", "github_read_file"),
            files = mapOf("manifest.json" to manifest, "main.js" to mainJs),
        )
    }

    private fun xiaohongshuConnector(): BuiltinConnectorTemplate {
        val manifest = """
            {
              "schema_version": 1,
              "id": "com.eta.connector.xiaohongshu",
              "name": "小红书",
              "description": "使用已登录的小红书 PC 网页会话提取笔记正文、无水印图片直链与下载配图。",
              "version": "1.1.0",
              "author": "Eta Flat",
              "category": "connector",
              "builtin": true,
              "entry": "main.js",
              "permissions": ["network", "fs", "tools.register", "auth"],
              "auth": {
                "type": "web_login",
                "login_url": "https://www.xiaohongshu.com/explore",
                "cookie_domains": [
                  "xiaohongshu.com",
                  "www.xiaohongshu.com",
                  "edith.xiaohongshu.com",
                  "xhscdn.com",
                  "sns-webpic-qc.xhscdn.com"
                ],
                "check_cookie": "web_session",
                "desktop_mode": true,
                "hint": "小红书网页版需桌面端视图才显示登录入口，点击下方按钮会以 PC 网页版打开，请完成账号登录后返回。若按关键词搜笔记，配合 browser_use（开启 desktop_mode）或 image_search 效果更好。"
              }
            }
        """.trimIndent()

        val mainJs = """
            function matchMeta(html, prop) {
              var re = new RegExp("<meta[^>]+(?:property|name)=[\"']" + prop + "[\"'][^>]+content=[\"']([^\"']+)[\"']", "i");
              var m = re.exec(html);
              return m ? m[1] : "";
            }

            Eta.tools.register({
              name: "xhs_fetch_note",
              description: "携带已登录会话读取已知的小红书笔记链接（xiaohongshu.com），提取标题、正文简介与配图链接列表。注意：按关键词搜索小红书笔记时请使用 image_search 或 browser_use（配合 desktop_mode: true），本工具仅解析已知笔记 URL。",
              parameters: {
                type: "object",
                properties: {
                  note_url: { type: "string", description: "小红书笔记完整 URL" }
                },
                required: ["note_url"]
              }
            }, function (args) {
              var url = String((args && args.note_url) || "").trim();
              if (!/^https:\/\/([a-z0-9.-]+\.)?xiaohongshu\.com\//i.test(url)) {
                return { ok: false, error: "仅支持 xiaohongshu.com 笔记链接" };
              }
              var resp = Eta.http.request({
                method: "GET",
                url: url,
                useAuth: true,
                headers: {
                  "Referer": "https://www.xiaohongshu.com/",
                  "Accept": "text/html,application/xhtml+xml"
                }
              });
              if (!resp || !resp.ok) {
                return { ok: false, connected: Eta.auth.isConnected(), status: resp ? resp.status : 0, error: "读取笔记页面失败" };
              }
              var html = String(resp.body || "");
              var title = matchMeta(html, "og:title") || "";
              if (!title) {
                var tm = /<title[^>]*>([^<]+)<\/title>/i.exec(html);
                title = tm ? tm[1].trim() : "";
              }
              var desc = matchMeta(html, "og:description") || matchMeta(html, "description") || "";
              var images = [];
              var seen = Object.create(null);
              var imgRe = /https?:\/\/[a-z0-9.-]*xhscdn\.com\/[^"'\\\s<>]+/gi;
              var match;
              while ((match = imgRe.exec(html)) !== null && images.length < 9) {
                var imgUrl = match[0].replace(/^http:\/\//i, "https://");
                if (!seen[imgUrl] && !/avatar|icon|logo/i.test(imgUrl)) {
                  seen[imgUrl] = true;
                  images.push({
                    url: imgUrl,
                    referer: "https://www.xiaohongshu.com/"
                  });
                }
              }
              return {
                ok: true,
                connected: Eta.auth.isConnected(),
                title: title,
                description: desc,
                count: images.length,
                images: images,
                source_url: url
              };
            });

            Eta.tools.register({
              name: "xhs_download_image",
              description: "下载小红书配图到插件私有目录（附带 Referer 与登录态）。",
              parameters: {
                type: "object",
                properties: {
                  url: { type: "string", description: "xhscdn 图片直链" },
                  filename: { type: "string", description: "可选保存文件名，默认自动生成" }
                },
                required: ["url"]
              }
            }, function (args) {
              var url = String((args && args.url) || "").trim();
              if (!url) return { ok: false, error: "缺少 url" };
              var name = String((args && args.filename) || "").replace(/[^A-Za-z0-9._-]/g, "_");
              var relPath = name ? ("downloads/" + name) : "";
              return Eta.http.download({
                url: url,
                path: relPath,
                useAuth: true,
                headers: { "Referer": "https://www.xiaohongshu.com/" }
              });
            });
        """.trimIndent()

        return BuiltinConnectorTemplate(
            id = "com.eta.connector.xiaohongshu",
            name = "小红书",
            description = "PC 模式登录后提取小红书笔记文案与高清配图链接并保存到本地",
            authType = PluginAuthType.WEB_LOGIN,
            badgeText = "PC 网页登录",
            toolNames = listOf("xhs_fetch_note", "xhs_download_image"),
            files = mapOf("manifest.json" to manifest, "main.js" to mainJs),
            version = "1.1.0",
        )
    }

    private fun bilibiliConnector(): BuiltinConnectorTemplate {
        val manifest = """
            {
              "schema_version": 1,
              "id": "com.eta.connector.bilibili",
              "name": "哔哩哔哩",
              "description": "使用已登录的 B 站会话按时间/热度检索视频、直查 UP 主与官方号最新投稿、读取视频详情与统计。",
              "version": "1.1.0",
              "author": "Eta Flat",
              "category": "connector",
              "builtin": true,
              "entry": "main.js",
              "permissions": ["storage", "network", "tools.register", "auth"],
              "auth": {
                "type": "web_login",
                "login_url": "https://passport.bilibili.com/login",
                "cookie_domains": [
                  "bilibili.com",
                  "www.bilibili.com",
                  "api.bilibili.com",
                  "passport.bilibili.com",
                  "hdslb.com",
                  "i0.hdslb.com"
                ],
                "check_cookie": "SESSDATA",
                "hint": "在内置浏览器登录 B 站账号后，检索视频、查询 UP 主最新投稿（内置 WBI 签名）与获取详情将自动携带登录态。"
              }
            }
        """.trimIndent()

        val mainJs = """
            function stripEm(text) {
              return String(text || "").replace(/<\/?em[^>]*>/gi, "").trim();
            }

            function pad2(n) {
              return n < 10 ? ("0" + n) : String(n);
            }

            function formatTimestamp(sec) {
              var n = Number(sec || 0);
              if (!n || isNaN(n)) return "";
              var d = new Date((n + 8 * 3600) * 1000);
              return d.getUTCFullYear() + "-" + pad2(d.getUTCMonth() + 1) + "-" + pad2(d.getUTCDate()) +
                " " + pad2(d.getUTCHours()) + ":" + pad2(d.getUTCMinutes());
            }

            function normalizeHttps(url) {
              var s = String(url || "").trim();
              if (!s) return "";
              if (s.indexOf("//") === 0) s = "https:" + s;
              return s.replace(/^http:\/\//i, "https://");
            }

            function utf8Bytes(str) {
              var bytes = [];
              var text = String(str || "");
              for (var i = 0; i < text.length; i += 1) {
                var c = text.charCodeAt(i);
                if (c < 0x80) {
                  bytes.push(c);
                } else if (c < 0x800) {
                  bytes.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
                } else if (c >= 0xd800 && c <= 0xdbff && i + 1 < text.length) {
                  var c2 = text.charCodeAt(i + 1);
                  if (c2 >= 0xdc00 && c2 <= 0xdfff) {
                    var cp = 0x10000 + ((c - 0xd800) << 10) + (c2 - 0xdc00);
                    bytes.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
                    i += 1;
                  } else {
                    bytes.push(0xef, 0xbf, 0xbd);
                  }
                } else {
                  bytes.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
                }
              }
              return bytes;
            }

            function md5Hex(input) {
              function addU(x, y) {
                var lsw = (x & 0xffff) + (y & 0xffff);
                var msw = (x >> 16) + (y >> 16) + (lsw >> 16);
                return (msw << 16) | (lsw & 0xffff);
              }
              function rol(num, cnt) {
                return (num << cnt) | (num >>> (32 - cnt));
              }
              function cmn(q, a, b, x, s, t) {
                return addU(rol(addU(addU(a, q), addU(x, t)), s), b);
              }
              function ff(a, b, c, d, x, s, t) { return cmn((b & c) | ((~b) & d), a, b, x, s, t); }
              function gg(a, b, c, d, x, s, t) { return cmn((b & d) | (c & (~d)), a, b, x, s, t); }
              function hh(a, b, c, d, x, s, t) { return cmn(b ^ c ^ d, a, b, x, s, t); }
              function ii(a, b, c, d, x, s, t) { return cmn(c ^ (b | (~d)), a, b, x, s, t); }

              var bytes = utf8Bytes(input);
              var bitLen = bytes.length * 8;
              bytes.push(0x80);
              while ((bytes.length % 64) !== 56) bytes.push(0);
              for (var b = 0; b < 8; b += 1) {
                bytes.push((b < 4) ? ((bitLen >>> (b * 8)) & 0xff) : 0);
              }

              var words = [];
              for (var i = 0; i < bytes.length; i += 4) {
                words.push(bytes[i] | (bytes[i + 1] << 8) | (bytes[i + 2] << 16) | (bytes[i + 3] << 24));
              }

              var a = 1732584193, b0 = -271733879, c = -1732584194, d = 271733878;
              for (var k = 0; k < words.length; k += 16) {
                var oa = a, ob = b0, oc = c, od = d;
                a = ff(a, b0, c, d, words[k + 0], 7, -680876936);
                d = ff(d, a, b0, c, words[k + 1], 12, -389564586);
                c = ff(c, d, a, b0, words[k + 2], 17, 606105819);
                b0 = ff(b0, c, d, a, words[k + 3], 22, -1044525330);
                a = ff(a, b0, c, d, words[k + 4], 7, -176418897);
                d = ff(d, a, b0, c, words[k + 5], 12, 1200080426);
                c = ff(c, d, a, b0, words[k + 6], 17, -1473231341);
                b0 = ff(b0, c, d, a, words[k + 7], 22, -45705983);
                a = ff(a, b0, c, d, words[k + 8], 7, 1770035416);
                d = ff(d, a, b0, c, words[k + 9], 12, -1958414417);
                c = ff(c, d, a, b0, words[k + 10], 17, -42063);
                b0 = ff(b0, c, d, a, words[k + 11], 22, -1990404162);
                a = ff(a, b0, c, d, words[k + 12], 7, 1804603682);
                d = ff(d, a, b0, c, words[k + 13], 12, -40341101);
                c = ff(c, d, a, b0, words[k + 14], 17, -1502002290);
                b0 = ff(b0, c, d, a, words[k + 15], 22, 1236535329);

                a = gg(a, b0, c, d, words[k + 1], 5, -165796510);
                d = gg(d, a, b0, c, words[k + 6], 9, -1069501632);
                c = gg(c, d, a, b0, words[k + 11], 14, 643717713);
                b0 = gg(b0, c, d, a, words[k + 0], 20, -373897302);
                a = gg(a, b0, c, d, words[k + 5], 5, -701558691);
                d = gg(d, a, b0, c, words[k + 10], 9, 38016083);
                c = gg(c, d, a, b0, words[k + 15], 14, -660478335);
                b0 = gg(b0, c, d, a, words[k + 4], 20, -405537848);
                a = gg(a, b0, c, d, words[k + 9], 5, 568446438);
                d = gg(d, a, b0, c, words[k + 14], 9, -1019803690);
                c = gg(c, d, a, b0, words[k + 3], 14, -187363961);
                b0 = gg(b0, c, d, a, words[k + 8], 20, 1163531501);
                a = gg(a, b0, c, d, words[k + 13], 5, -1444681467);
                d = gg(d, a, b0, c, words[k + 2], 9, -51403784);
                c = gg(c, d, a, b0, words[k + 7], 14, 1735328473);
                b0 = gg(b0, c, d, a, words[k + 12], 20, -1926607734);

                a = hh(a, b0, c, d, words[k + 5], 4, -378558);
                d = hh(d, a, b0, c, words[k + 8], 11, -2022574463);
                c = hh(c, d, a, b0, words[k + 11], 16, 1839030562);
                b0 = hh(b0, c, d, a, words[k + 14], 23, -35309556);
                a = hh(a, b0, c, d, words[k + 1], 4, -1530992060);
                d = hh(d, a, b0, c, words[k + 4], 11, 1272893353);
                c = hh(c, d, a, b0, words[k + 7], 16, -155497632);
                b0 = hh(b0, c, d, a, words[k + 10], 23, -1094730640);
                a = hh(a, b0, c, d, words[k + 13], 4, 681279174);
                d = hh(d, a, b0, c, words[k + 0], 11, -358537222);
                c = hh(c, d, a, b0, words[k + 3], 16, -722521979);
                b0 = hh(b0, c, d, a, words[k + 6], 23, 76029189);
                a = hh(a, b0, c, d, words[k + 9], 4, -640364487);
                d = hh(d, a, b0, c, words[k + 12], 11, -421815835);
                c = hh(c, d, a, b0, words[k + 15], 16, 530742520);
                b0 = hh(b0, c, d, a, words[k + 2], 23, -995338651);

                a = ii(a, b0, c, d, words[k + 0], 6, -198630844);
                d = ii(d, a, b0, c, words[k + 7], 10, 1126891415);
                c = ii(c, d, a, b0, words[k + 14], 15, -1416354905);
                b0 = ii(b0, c, d, a, words[k + 5], 21, -57434055);
                a = ii(a, b0, c, d, words[k + 12], 6, 1700485571);
                d = ii(d, a, b0, c, words[k + 3], 10, -1894986606);
                c = ii(c, d, a, b0, words[k + 10], 15, -1051523);
                b0 = ii(b0, c, d, a, words[k + 1], 21, -2054922799);
                a = ii(a, b0, c, d, words[k + 8], 6, 1873313359);
                d = ii(d, a, b0, c, words[k + 15], 10, -30611744);
                c = ii(c, d, a, b0, words[k + 6], 15, -1560198380);
                b0 = ii(b0, c, d, a, words[k + 13], 21, 1309151649);
                a = ii(a, b0, c, d, words[k + 4], 6, -145523070);
                d = ii(d, a, b0, c, words[k + 11], 10, -1120210379);
                c = ii(c, d, a, b0, words[k + 2], 15, 718787259);
                b0 = ii(b0, c, d, a, words[k + 9], 21, -343485551);

                a = addU(a, oa); b0 = addU(b0, ob); c = addU(c, oc); d = addU(d, od);
              }

              function wordHex(w) {
                var hex = "0123456789abcdef";
                var out = "";
                for (var j = 0; j < 4; j += 1) {
                  var byteVal = (w >>> (j * 8)) & 0xff;
                  out += hex.charAt((byteVal >> 4) & 0x0f) + hex.charAt(byteVal & 0x0f);
                }
                return out;
              }
              return wordHex(a) + wordHex(b0) + wordHex(c) + wordHex(d);
            }

            var MIXIN_KEY_ENC_TAB = [
              46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
              27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
              37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
              22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
            ];

            function extractWbiPart(url) {
              var s = String(url || "");
              var slash = s.lastIndexOf("/");
              var file = slash >= 0 ? s.slice(slash + 1) : s;
              var dot = file.indexOf(".");
              return dot >= 0 ? file.slice(0, dot) : file;
            }

            function getWbiMixinKey(forceRefresh) {
              if (!forceRefresh) {
                var cached = Eta.storage.get("wbi_cache");
                if (cached && cached.mixinKey && cached.ts && (Date.now() - cached.ts < 600000)) {
                  return cached.mixinKey;
                }
              }
              var navResp = Eta.http.request({
                method: "GET",
                url: "https://api.bilibili.com/x/web-interface/nav",
                useAuth: true,
                headers: {
                  "Referer": "https://www.bilibili.com/",
                  "Accept": "application/json"
                }
              });
              if (!navResp || !navResp.ok) return "";
              var navJson = JSON.parse(navResp.body);
              var wbi = navJson && navJson.data && navJson.data.wbi_img;
              if (!wbi || !wbi.img_url || !wbi.sub_url) return "";
              var rawKey = extractWbiPart(wbi.img_url) + extractWbiPart(wbi.sub_url);
              var mixin = "";
              for (var i = 0; i < 32; i += 1) {
                var idx = MIXIN_KEY_ENC_TAB[i];
                if (idx < rawKey.length) mixin += rawKey.charAt(idx);
              }
              if (mixin) {
                Eta.storage.set("wbi_cache", { mixinKey: mixin, ts: Date.now() });
              }
              return mixin;
            }

            function signWbiQuery(params, forceRefresh) {
              var mixinKey = getWbiMixinKey(forceRefresh);
              if (!mixinKey) return "";
              var merged = Object.create(null);
              var keys = Object.keys(params || {});
              for (var i = 0; i < keys.length; i += 1) {
                merged[keys[i]] = params[keys[i]];
              }
              merged.wts = Math.floor(Date.now() / 1000);
              var sortedKeys = Object.keys(merged).sort();
              var pairs = [];
              for (var j = 0; j < sortedKeys.length; j += 1) {
                var k = sortedKeys[j];
                var v = String(merged[k] === undefined || merged[k] === null ? "" : merged[k]).replace(/[!'()*]/g, "");
                pairs.push(encodeURIComponent(k) + "=" + encodeURIComponent(v));
              }
              var query = pairs.join("&");
              return query + "&w_rid=" + md5Hex(query + mixinKey);
            }

            function searchBiliUsers(keyword, limit, page) {
              var url = "https://api.bilibili.com/x/web-interface/search/type?search_type=bili_user&keyword=" +
                encodeURIComponent(keyword) + "&page=" + (page || 1);
              var resp = Eta.http.request({
                method: "GET",
                url: url,
                useAuth: true,
                headers: {
                  "Referer": "https://www.bilibili.com/",
                  "Accept": "application/json"
                }
              });
              if (!resp || !resp.ok) {
                return { ok: false, connected: Eta.auth.isConnected(), status: resp ? resp.status : 0, error: "B站用户搜索请求失败" };
              }
              var json = JSON.parse(resp.body);
              var list = (json && json.data && json.data.result) || [];
              var items = [];
              for (var i = 0; i < list.length && items.length < limit; i += 1) {
                var u = list[i];
                var ov = u.official_verify || {};
                var isOfficial = (ov.type !== undefined && ov.type !== null && ov.type >= 0);
                items.push({
                  mid: String(u.mid || ""),
                  uname: stripEm(u.uname || ""),
                  usign: String(u.usign || ""),
                  fans: u.fans || 0,
                  videos: u.videos || 0,
                  is_official: isOfficial,
                  official_title: String(ov.desc || ""),
                  face: normalizeHttps(u.upic || ""),
                  space_url: u.mid ? ("https://space.bilibili.com/" + u.mid) : ""
                });
              }
              return { ok: true, connected: Eta.auth.isConnected(), search_type: "bili_user", count: items.length, items: items };
            }

            Eta.tools.register({
              name: "bili_search",
              description: "在哔哩哔哩搜索视频或 UP 主，支持 order=pubdate 按最新发布排序或 order=click 按最多播放排序。查官方号/UP主最新投稿推荐直接用 bili_user_videos。",
              parameters: {
                type: "object",
                properties: {
                  keyword: { type: "string", description: "搜索关键词" },
                  search_type: { type: "string", description: "搜索类型：video（视频，默认）或 bili_user（UP主/官方号）" },
                  order: { type: "string", description: "视频排序：totalrank（综合，默认）、pubdate（最新发布）、click（最多播放）、stow（最多收藏）" },
                  limit: { type: "integer", description: "返回条数 1..12，默认 8" },
                  page: { type: "integer", description: "页码，默认 1" }
                },
                required: ["keyword"]
              }
            }, function (args) {
              var kw = String((args && args.keyword) || "").trim();
              if (!kw) return { ok: false, error: "缺少 keyword" };
              var limit = Math.max(1, Math.min(12, Number((args && args.limit) || 8) || 8));
              var page = Math.max(1, Number((args && args.page) || 1) || 1);
              var searchType = String((args && args.search_type) || "video").trim();
              if (searchType === "bili_user") {
                return searchBiliUsers(kw, limit, page);
              }
              var order = String((args && args.order) || "totalrank").trim() || "totalrank";
              var url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=" +
                encodeURIComponent(kw) + "&order=" + encodeURIComponent(order) + "&page=" + page;
              var resp = Eta.http.request({
                method: "GET",
                url: url,
                useAuth: true,
                headers: {
                  "Referer": "https://www.bilibili.com/",
                  "Accept": "application/json"
                }
              });
              if (!resp || !resp.ok) {
                return { ok: false, connected: Eta.auth.isConnected(), status: resp ? resp.status : 0, error: "B站搜索接口请求失败" };
              }
              var json = JSON.parse(resp.body);
              var list = (json && json.data && json.data.result) || [];
              var items = [];
              for (var i = 0; i < list.length && items.length < limit; i += 1) {
                var v = list[i];
                items.push({
                  bvid: v.bvid || "",
                  aid: v.aid || 0,
                  title: stripEm(v.title),
                  author: v.author || "",
                  mid: v.mid ? String(v.mid) : "",
                  pubdate: v.pubdate || 0,
                  pubdate_text: formatTimestamp(v.pubdate),
                  play: v.play || 0,
                  danmaku: v.video_review || 0,
                  duration: v.duration || "",
                  pic: normalizeHttps(v.pic || ""),
                  referer: "https://www.bilibili.com/",
                  url: v.bvid ? ("https://www.bilibili.com/video/" + v.bvid) : (v.arcurl || "")
                });
              }
              return { ok: true, connected: Eta.auth.isConnected(), search_type: "video", order: order, count: items.length, items: items };
            });

            Eta.tools.register({
              name: "bili_user_videos",
              description: "查询指定 B 站 UP 主或官方账号的投稿视频列表（默认按最新发布 order=pubdate，内置 WBI 签名一次直达，无需打开网页）。可直接传 mid，或传 up_name 自动匹配对应官方号/UP主。",
              parameters: {
                type: "object",
                properties: {
                  mid: { type: "string", description: "UP 主 UID（与 up_name 二选一）" },
                  up_name: { type: "string", description: "UP 主名称或官方号名称（如 异环），未传 mid 时自动搜索优先匹配官方认证号" },
                  keyword: { type: "string", description: "可选：在投稿标题内筛选的关键词" },
                  order: { type: "string", description: "排序：pubdate（最新发布，默认）、click（最多播放）、stow（最多收藏）" },
                  limit: { type: "integer", description: "返回条数 1..15，默认 10" },
                  page: { type: "integer", description: "页码，默认 1" }
                }
              }
            }, function (args) {
              var mid = String((args && args.mid) || "").replace(/[^0-9]/g, "");
              var upName = String((args && args.up_name) || "").trim();
              var matchedUp = null;
              if (!mid) {
                if (!upName) return { ok: false, error: "请至少提供 mid 或 up_name" };
                var userRes = searchBiliUsers(upName, 8, 1);
                if (!userRes.ok || !userRes.items || userRes.items.length === 0) {
                  return { ok: false, connected: Eta.auth.isConnected(), error: "未找到匹配的 UP 主：" + upName };
                }
                var lowerTarget = upName.toLowerCase();
                for (var i = 0; i < userRes.items.length; i += 1) {
                  var cand = userRes.items[i];
                  if (cand.is_official && cand.uname.toLowerCase().indexOf(lowerTarget) >= 0) {
                    matchedUp = cand;
                    break;
                  }
                }
                if (!matchedUp) {
                  for (var j = 0; j < userRes.items.length; j += 1) {
                    if (userRes.items[j].is_official) {
                      matchedUp = userRes.items[j];
                      break;
                    }
                  }
                }
                if (!matchedUp) matchedUp = userRes.items[0];
                mid = matchedUp.mid;
              }

              var limit = Math.max(1, Math.min(15, Number((args && args.limit) || 10) || 10));
              var page = Math.max(1, Number((args && args.page) || 1) || 1);
              var order = String((args && args.order) || "pubdate").trim() || "pubdate";
              var keyword = String((args && args.keyword) || "").trim();
              var reqParams = {
                mid: mid,
                ps: limit,
                pn: page,
                order: order,
                tid: 0,
                keyword: keyword
              };

              var signed = signWbiQuery(reqParams, false);
              if (!signed) {
                return { ok: false, connected: Eta.auth.isConnected(), error: "获取 B 站 WBI 签名密钥失败，请检查网络与登录态" };
              }
              var referer = "https://space.bilibili.com/" + mid + "/video";
              var resp = Eta.http.request({
                method: "GET",
                url: "https://api.bilibili.com/x/space/wbi/arc/search?" + signed,
                useAuth: true,
                headers: {
                  "Referer": referer,
                  "Accept": "application/json"
                }
              });
              var parsed = (resp && resp.body) ? JSON.parse(resp.body) : null;
              if (parsed && (parsed.code === -403 || parsed.code === -352)) {
                signed = signWbiQuery(reqParams, true);
                if (signed) {
                  resp = Eta.http.request({
                    method: "GET",
                    url: "https://api.bilibili.com/x/space/wbi/arc/search?" + signed,
                    useAuth: true,
                    headers: { "Referer": referer, "Accept": "application/json" }
                  });
                  parsed = (resp && resp.body) ? JSON.parse(resp.body) : null;
                }
              }
              if (!resp || !resp.ok || !parsed || parsed.code !== 0) {
                return {
                  ok: false,
                  connected: Eta.auth.isConnected(),
                  mid: mid,
                  status: resp ? resp.status : 0,
                  api_code: parsed ? parsed.code : null,
                  error: (parsed && parsed.message) || "读取 UP 主投稿列表失败"
                };
              }
              var vlist = (parsed.data && parsed.data.list && parsed.data.list.vlist) || [];
              var items = [];
              for (var k = 0; k < vlist.length; k += 1) {
                var item = vlist[k];
                items.push({
                  bvid: item.bvid || "",
                  title: String(item.title || ""),
                  author: String(item.author || (matchedUp ? matchedUp.uname : "")),
                  mid: mid,
                  created: item.created || 0,
                  pubdate_text: formatTimestamp(item.created),
                  play: item.play || 0,
                  comment: item.comment || 0,
                  length: item.length || "",
                  pic: normalizeHttps(item.pic || ""),
                  description: String(item.description || "").slice(0, 400),
                  referer: "https://www.bilibili.com/",
                  url: item.bvid ? ("https://www.bilibili.com/video/" + item.bvid) : ""
                });
              }
              return {
                ok: true,
                connected: Eta.auth.isConnected(),
                mid: mid,
                up_name: matchedUp ? matchedUp.uname : (items[0] ? items[0].author : ""),
                official_title: matchedUp ? matchedUp.official_title : "",
                order: order,
                count: items.length,
                items: items
              };
            });

            Eta.tools.register({
              name: "bili_video_info",
              description: "获取指定 BV 号或 B 站视频链接的详细信息、简介、UP 主、发布时间与统计数据。",
              parameters: {
                type: "object",
                properties: {
                  bvid: { type: "string", description: "BV 号（如 BV1xx411c7mD）或 B 站视频链接" }
                },
                required: ["bvid"]
              }
            }, function (args) {
              var raw = String((args && args.bvid) || "").trim();
              var m = /(BV[0-9A-Za-z]+)/.exec(raw);
              if (!m) return { ok: false, error: "无法识别合法 BV 号" };
              var bvid = m[1];
              var resp = Eta.http.request({
                method: "GET",
                url: "https://api.bilibili.com/x/web-interface/view?bvid=" + encodeURIComponent(bvid),
                useAuth: true,
                headers: {
                  "Referer": "https://www.bilibili.com/video/" + bvid,
                  "Accept": "application/json"
                }
              });
              if (!resp || !resp.ok) {
                return { ok: false, status: resp ? resp.status : 0, error: "读取视频详情失败" };
              }
              var json = JSON.parse(resp.body);
              var d = json && json.data;
              if (!d) return { ok: false, error: (json && json.message) || "视频数据为空" };
              return {
                ok: true,
                bvid: d.bvid,
                title: d.title,
                desc: String(d.desc || "").slice(0, 4000),
                author: d.owner ? d.owner.name : "",
                mid: d.owner && d.owner.mid ? String(d.owner.mid) : "",
                pubdate: d.pubdate || 0,
                pubdate_text: formatTimestamp(d.pubdate),
                pic: normalizeHttps(d.pic || ""),
                referer: "https://www.bilibili.com/",
                view: d.stat ? d.stat.view : 0,
                like: d.stat ? d.stat.like : 0,
                coin: d.stat ? d.stat.coin : 0,
                favorite: d.stat ? d.stat.favorite : 0,
                url: "https://www.bilibili.com/video/" + d.bvid
              };
            });
        """.trimIndent()

        return BuiltinConnectorTemplate(
            id = "com.eta.connector.bilibili",
            name = "哔哩哔哩",
            description = "登录后支持按时间搜视频、直查 UP 主与官方号最新投稿及视频详情",
            authType = PluginAuthType.WEB_LOGIN,
            badgeText = "网页登录态",
            toolNames = listOf("bili_search", "bili_user_videos", "bili_video_info"),
            files = mapOf("manifest.json" to manifest, "main.js" to mainJs),
            version = "1.1.0",
        )
    }
}
