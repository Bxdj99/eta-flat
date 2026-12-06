package com.gaeul.allin;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Downloads caller-provided images using only public addresses validated by the connection's DNS resolver. */
final class DoubaoWorkImageSource {
    private static final int MAX_REDIRECTS = 3;
    private static final long MAX_DOWNLOAD_MS = 30_000L;
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(host -> requirePublicAnswers(Dns.SYSTEM.lookup(host)))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

    private DoubaoWorkImageSource() {}

    static HttpUrl validateUrl(HttpUrl url) throws IOException {
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
                || url.port() != (url.isHttps() ? 443 : 80)) {
            throw blocked();
        }
        String host = url.host();
        if (host.indexOf(':') >= 0 || host.matches("[0-9.]+")) {
            if (!publicAddress(InetAddress.getByName(host))) throw blocked();
        }
        return url;
    }

    static List<InetAddress> requirePublicAnswers(List<InetAddress> addresses) throws UnknownHostException {
        if (addresses.isEmpty()) throw new UnknownHostException("No public image address");
        for (InetAddress address : addresses) {
            if (!publicAddress(address)) throw new UnknownHostException("Non-public image address");
        }
        return addresses;
    }

    private static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255;
        int second = bytes[1] & 255;
        int third = bytes[2] & 255;
        if (bytes.length == 4) {
            return first != 0 && first < 224
                    && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 192 && second == 0 && (third == 0 || third == 2))
                    && !(first == 192 && second == 88 && third == 99)
                    && !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                    && !(first == 203 && second == 0 && third == 113);
        }
        // Exclude private and special-purpose networks, including IPv4 tunneling prefixes.
        return (first & 0xe0) == 0x20 && !(first == 0x20 && second == 2)
                && !(first == 0x20 && second == 1 && (third < 2 || (third == 0x0d && (bytes[3] & 255) == 0xb8)))
                && !(first == 0x3f && (second & 0xf0) == 0xf0);
    }

    static byte[] download(String value, RequestContext request) throws IOException {
        HttpUrl url = validateUrl(HttpUrl.parse(value));
        NetworkPolicy.Snapshot network = request == null ? NetworkPolicy.capture() : request.network;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_DOWNLOAD_MS);
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            requireDirect(network, url);
            if (request != null) request.check();
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (request != null) remaining = Math.min(remaining, request.remainingMillis());
            if (remaining <= 0) throw new java.net.SocketTimeoutException("Image download deadline exceeded");
            Call call = CLIENT.newCall(new Request.Builder().url(url).header("Accept", "image/*").build());
            call.timeout().timeout(remaining, TimeUnit.MILLISECONDS);
            Runnable cancel = call::cancel;
            if (request != null) request.onClose(cancel);
            try (Response response = call.execute()) {
                if (response.isRedirect()) {
                    if (redirects == MAX_REDIRECTS) throw blocked();
                    String location = response.header("Location");
                    url = resolveRedirect(url, location);
                    continue;
                }
                ResponseBody body = response.body();
                if (!response.isSuccessful() || body == null) {
                    throw new DoubaoWorkAuth.Failure(502, "image_fetch_failed", "下载图片失败（HTTP " + response.code() + "）");
                }
                if (body.contentLength() > DoubaoWorkImage.MAX_IMAGE_BYTES) {
                    throw new DoubaoWorkAuth.Failure(400, "image_too_large", "图片超过 20MB 限制");
                }
                return DoubaoWorkImage.readBounded(body.byteStream(), DoubaoWorkImage.MAX_IMAGE_BYTES);
            } catch (DoubaoWorkAuth.Failure failure) {
                throw failure;
            } catch (UnknownHostException rejected) {
                throw blocked();
            } finally {
                if (request != null) request.removeCleanup(cancel);
            }
        }
        throw blocked();
    }

    static HttpUrl resolveRedirect(HttpUrl origin, String location) throws IOException {
        HttpUrl target = validateUrl(location == null ? null : origin.resolve(location));
        if (origin.isHttps() && !target.isHttps()) throw blocked();
        return target;
    }

    private static void requireDirect(NetworkPolicy.Snapshot network, HttpUrl url) throws IOException {
        Proxy configured = network.httpProxy(url.url());
        ProxySelector selector = ProxySelector.getDefault();
        if (configured == null && selector != null) {
            List<Proxy> proxies = selector.select(url.uri());
            configured = proxies == null || proxies.isEmpty() ? null : proxies.get(0);
        }
        if (configured != null && configured.type() != Proxy.Type.DIRECT) {
            throw new DoubaoWorkAuth.Failure(400, "image_proxy_unsupported", "代理模式下请使用内嵌图片，无法安全校验远程图片目标");
        }
    }

    private static DoubaoWorkAuth.Failure blocked() {
        return new DoubaoWorkAuth.Failure(400, "unsafe_image_url", "远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片");
    }
}
