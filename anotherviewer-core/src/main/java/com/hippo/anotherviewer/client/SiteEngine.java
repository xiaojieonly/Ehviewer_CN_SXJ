/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.anotherviewer.client;

import static com.hippo.anotherviewer.client.data.ListUrlBuilder.MODE_NORMAL;

import com.hippo.anotherviewer.util.TextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.hippo.anotherviewer.util.Pair;


import com.hippo.anotherviewer.AppConfig;
import com.hippo.anotherviewer.SiteApplication;
import com.hippo.anotherviewer.GetText;
import com.hippo.anotherviewer.R;
import com.hippo.anotherviewer.Settings;
import com.hippo.anotherviewer.client.data.ArchiverData;
import com.hippo.anotherviewer.client.data.SiteNewsDetail;
import com.hippo.anotherviewer.client.data.SiteTopListDetail;
import com.hippo.anotherviewer.client.data.GalleryCommentList;
import com.hippo.anotherviewer.client.data.GalleryDetail;
import com.hippo.anotherviewer.client.data.GalleryInfo;
import com.hippo.anotherviewer.client.data.HomeDetail;
import com.hippo.anotherviewer.client.data.TorrentInfo;
import com.hippo.anotherviewer.client.data.userTag.TagPushParam;
import com.hippo.anotherviewer.client.data.userTag.UserTag;
import com.hippo.anotherviewer.client.data.userTag.UserTagList;
import com.hippo.anotherviewer.client.data.PreviewSet;
import com.hippo.anotherviewer.client.exception.CancelledException;
import com.hippo.anotherviewer.client.exception.SiteException;
import com.hippo.anotherviewer.client.exception.NoHAtHClientException;
import com.hippo.anotherviewer.client.exception.ParseException;
import com.hippo.anotherviewer.client.parser.ArchiveParser;
import com.hippo.anotherviewer.client.parser.SiteEventParse;
import com.hippo.anotherviewer.client.parser.SiteHomeParser;
import com.hippo.anotherviewer.client.parser.FavoritesParser;
import com.hippo.anotherviewer.client.parser.ForumsParser;
import com.hippo.anotherviewer.client.parser.GalleryApiParser;
import com.hippo.anotherviewer.client.parser.GalleryDetailParser;
import com.hippo.anotherviewer.client.parser.GalleryListParser;
import com.hippo.anotherviewer.client.parser.GalleryPageApiParser;
import com.hippo.anotherviewer.client.parser.GalleryPageParser;
import com.hippo.anotherviewer.client.parser.GalleryTokenApiParser;
import com.hippo.anotherviewer.client.parser.GetEditCommentParser;
import com.hippo.anotherviewer.client.parser.MyTagLitParser;
import com.hippo.anotherviewer.client.parser.ProfileParser;
import com.hippo.anotherviewer.client.parser.RateGalleryParser;
import com.hippo.anotherviewer.client.parser.SignInParser;
import com.hippo.anotherviewer.client.parser.TopListParser;
import com.hippo.anotherviewer.client.parser.TorrentParser;
import com.hippo.anotherviewer.client.parser.VoteCommentParser;
import com.hippo.network.StatusCodeException;
import com.hippo.util.ExceptionUtils;
import com.hippo.util.FileUtils;
import com.hippo.lib.yorozuya.AssertUtils;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.select.Elements;

public class SiteEngine {

    private static final Logger logger = LoggerFactory.getLogger(SiteEngine.class);
    private static final String TAG = SiteEngine.class.getSimpleName();

    private static final String SAD_PANDA_DISPOSITION = "inline; filename=\"sadpanda.jpg\"";
    private static final String SAD_PANDA_TYPE = "image/gif";
    private static final String SAD_PANDA_LENGTH = "9615";

    private static final String KOKOMADE_URL = "https://exhentai.org/img/kokomade.jpg";

    public static final MediaType MEDIA_TYPE_JSON = MediaType.get("application/json; charset=utf-8");
    public static final MediaType MEDIA_TYPE_URLENCODED = MediaType.get("application/x-www-form-urlencoded");
    private static final MediaType MEDIA_TYPE_JPEG = MediaType.get("image/jpeg");

    private static final Pattern PATTERN_NEED_HATH_CLIENT = Pattern.compile("(You must have a H@H client assigned to your account to use this feature\\.)");

    /** 异常消息里附带的 "ban expires in ..." 片段最大长度，避免把整页 HTML 塞进异常。 */
    private static final int BAN_EXPIRY_SNIPPET_MAX_LENGTH = 80;

    /**
     * 封禁页到期短语，如 "ban expires in 8 hours and 41 minutes"、"ban expires in 1 day,
     * 2 hours, and 3 minutes"。只匹配时长部分，避免把短语之后的无关数字（如 "wait 30
     * minutes"）拼进片段、被 web 层 parseBanRemainingMs 一并累加。
     */
    private static final Pattern PATTERN_BAN_EXPIRY = Pattern.compile(
            "ban expires in\\s+\\d+\\s*(?:day|hour|minute|second)s?"
                    + "(?:(?:\\s*,\\s*(?:and\\s+)?|\\s+and\\s+|\\s+&\\s+|\\s+)\\d+\\s*(?:day|hour|minute|second)s?)*",
            Pattern.CASE_INSENSITIVE);

    public static SiteFilter sSiteFilter;

    /**
     * 确保过滤器单例存在。**不覆盖**已经通过 {@link SiteFilter#install} 注入的
     * 规则集——web 侧启动时先装规则、后走这里，覆盖一次就等于把拉黑清空。
     */
    public static void initialize() {
        if (sSiteFilter == null) {
            sSiteFilter = SiteFilter.getInstance();
        }
    }

    private static void doThrowException(Call call, int code, Headers headers,
                                         String body, Throwable e) throws Throwable {
        if (call.isCanceled()) {
            throw new CancelledException();
        }

        // Check sad panda
        if (headers != null && SAD_PANDA_DISPOSITION.equals(headers.get("Content-Disposition")) &&
                SAD_PANDA_TYPE.equals(headers.get("Content-Type")) &&
                SAD_PANDA_LENGTH.equals(headers.get("Content-Length"))) {
            throw new SiteException("Sad Panda");
        }

        // Check kokomade
        if (body != null && body.contains(KOKOMADE_URL)) {
            throw new SiteException("今回はここまで\n\n" + GetText.getString(R.string.kokomade_tip));
        }

        if (e instanceof ParseException) {
            if (body != null && !body.contains("<")) {
                // 诊断：空/非 HTML body 时带上 HTTP 状态码与请求 URL——原先直接
                // throw new SiteException(body)，body 为空串时日志只剩 "SiteException: "
                // （空消息），状态码在此分支被吞掉，根因不可定位（2026-12-26 事故）。
                String url = (call != null && call.request() != null)
                        ? call.request().url().toString() : "<no-url>";
                String snippet = body.length() > 120 ? body.substring(0, 120) + "…" : body;
                throw new SiteException("HTTP " + code + " non-HTML body for " + url
                        + (snippet.isEmpty() ? " (empty)" : ": " + snippet));
            } else if (TextUtil.isEmpty(body)) {
                throw new SiteException(GetText.getString(R.string.error_empty_html));
            } else {
                if (Settings.getSaveParseErrorBody()) {
                    AppConfig.saveParseErrorBody((ParseException) e);
                }
                throw new SiteException(GetText.getString(R.string.error_parse_error));
            }
        }
        if (e instanceof SiteException){
            throw e;
        }

        if (code >= 400) {
            throw new StatusCodeException(code);
        }

        if (e != null) {
            throw e;
        }
    }

    private static void throwException(Call call, int code, Headers headers,
                                       String body, Throwable e) throws Throwable {
        try {
            doThrowException(call, code, headers, body, e);
        } catch (Throwable error) {
            error.printStackTrace();
            throw error;
        }
    }

    /** 登录响应异常分类（P0-3）：调用方据此映射可区分的用户可见错误码。 */
    public enum LoginResponseKind {
        /** Cloudflare 挑战页（JS challenge / turnstile / 拦截页）。 */
        CLOUDFLARE,
        /** 登录表单回显：凭据未被接受且无站点错误文本。 */
        FORM_ECHO,
        /** 空或非 HTML body（常见于 CF/网络层异常）。 */
        EMPTY_NON_HTML
    }

    /**
     * {@link #signIn} 收到挑战页 / 登录表单回显 / 空非 HTML body 时抛出——即响应
     * 不是可解析的登录结果。继承 {@link SiteException}，故 {@code throwException}
     * 的 SiteException 分支会原样透传，不会被吞成 ParseException。
     */
    public static class LoginResponseException extends SiteException {
        private final LoginResponseKind kind;

        public LoginResponseException(LoginResponseKind kind, String detailMessage) {
            super(detailMessage);
            this.kind = kind;
        }

        public LoginResponseKind getKind() {
            return kind;
        }
    }

    /**
     * 保守的 Cloudflare 标记清单（小写子串匹配）。刻意收窄：误判 CLOUDFLARE 会
     * 掩盖真实的凭据错误。裸 "cloudflare"/"cdn-cgi" 不算标记——CF 代理后的正常
     * EH 页面也可能引用它们。
     */
    private static final String[] CF_CHALLENGE_MARKERS = {
            "just a moment",
            "checking your browser",
            "challenge-platform",
            "challenges.cloudflare.com",
            "cf-turnstile",
            "cf_chl",
            "attention required",
    };

    /** EH 登录表单字段（大写 W 归一化后）——只出现在真实登录表单上。 */
    private static final String LOGIN_FORM_MARKER = "name=\"password\"";
    private static final String LOGIN_SUCCESS_MARKER = "you are now logged in as";
    private static final String LOGIN_ERROR_MARKER = "the error returned was";
    private static final String LOGIN_ERROR_MARKER_POSTCOLOR = "<span class=\"postcolor\">";

    /**
     * 分类登录（或 bootstrap）响应。body 看起来是正常可解析页面时返回 null，
     * 否则返回检出的异常形态。public 供 web 侧 bootstrap（home.php GET）复用
     * 同一口径。
     */
    public static LoginResponseKind classifyLoginResponse(int code, String body) {
        if (body == null || body.trim().isEmpty() || !body.contains("<")) {
            return LoginResponseKind.EMPTY_NON_HTML;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        for (String marker : CF_CHALLENGE_MARKERS) {
            if (lower.contains(marker)) {
                return LoginResponseKind.CLOUDFLARE;
            }
        }
        boolean formEcho = lower.contains(LOGIN_FORM_MARKER)
                && !lower.contains(LOGIN_SUCCESS_MARKER)
                && !lower.contains(LOGIN_ERROR_MARKER)
                && !lower.contains(LOGIN_ERROR_MARKER_POSTCOLOR);
        if (formEcho) {
            return LoginResponseKind.FORM_ECHO;
        }
        return null;
    }

    public static String signIn(SiteClient.Task task, OkHttpClient okHttpClient,
                                String username, String password) throws Throwable {
        FormBody.Builder builder = new FormBody.Builder()
                .add("UserName", username)
                .add("PassWord", password)
                .add("submit", "Log me in")
                .add("CookieDate", "1")
                .add("temporary_https", "off");
        String url = SiteUrl.API_SIGN_IN;
        String referer = "https://forums.e-hentai.org/index.php?act=Login&CODE=00";
        String origin = "https://forums.e-hentai.org";
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            // P0-3：先分类异常响应（CF 挑战 / 登录表单回显 / 空非 HTML），让调用方
            // 拿到可区分的错误码，而不是一律吞成通用解析失败。
            LoginResponseKind kind = classifyLoginResponse(code, body);
            if (kind != null) {
                throw new LoginResponseException(kind,
                        "sign-in response was " + kind + " (HTTP " + code + ")");
            }
            return SignInParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    private static void fillGalleryList(SiteClient.Task task, OkHttpClient okHttpClient, List<GalleryInfo> list, String url, boolean filter) throws Throwable {
        // Filter title and uploader
        if (filter) {
            for (int i = 0, n = list.size(); i < n; i++) {
                GalleryInfo info = list.get(i);
                if (!sSiteFilter.filterTitle(info) || !sSiteFilter.filterUploader(info)) {
                    list.remove(i);
                    i--;
                    n--;
                }
            }
        }

        boolean hasTags = false;
        boolean hasPages = false;
        boolean hasRated = false;
        for (GalleryInfo gi : list) {
            if (gi.simpleTags != null) {
                hasTags = true;
            }
            if (gi.pages != 0) {
                hasPages = true;
            }
            if (gi.rated) {
                hasRated = true;
            }
        }

        boolean needApi = (filter && sSiteFilter.needTags() && !hasTags) ||
                (Settings.getShowGalleryPages() && !hasPages) ||
                hasRated;
        if (needApi) {
            fillGalleryListByApi(task, okHttpClient, list, url);
        }

        // Filter tag
        if (filter) {
            for (int i = 0, n = list.size(); i < n; i++) {
                GalleryInfo info = list.get(i);
                // Thumbnail mode need filter uploader again
                if (!sSiteFilter.filterUploader(info) || !sSiteFilter.filterTag(info) || !sSiteFilter.filterTagNamespace(info)) {
                    list.remove(i);
                    i--;
                    n--;
                }
            }
        }

        for (GalleryInfo info : list) {
            info.thumb = SiteUrl.getFixedPreviewThumbUrl(info.thumb);
        }
    }

    /**
     * EH 封禁页是 HTTP 200 的普通页面（没有 itg 列表），解析器只会得到空结果，
     * 上层因此误以为「没有新作品」而继续重试。这里统一识别封禁页并抛
     * SiteException（消息含 rate，web 层按限流退避），让调用方停止打请求。
     * 异常消息同时保留封禁页的 "ban expires in ..." 到期片段（去除 HTML 标签，
     * 只留到期短语本身、最多 80 字符），供 web 层
     * EhAvailabilityService.parseBanRemainingMs 解析准确的解封时长。
     */
    private static void throwIfBanned(String body) throws SiteException {
        if (body == null || body.isEmpty()) {
            return;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        boolean banned = lower.contains("temporarily banned")
                || lower.contains("excessive pageloads")
                || lower.contains("excessive request rate")
                || lower.contains("ban expires in");
        if (!banned) {
            return;
        }
        String message = "Your IP address has been temporarily banned for excessive request rate";
        String expiry = extractBanExpirySnippet(body);
        if (expiry != null) {
            message += ". The " + expiry;
        }
        throw new SiteException(message);
    }

    /**
     * 从封禁页 HTML 提取 "ban expires in ..." 到期片段：Jsoup 去标签（空白归一为
     * 单空格，供单行日志）、转小写，优先只取到期短语本身，匹配不到时退回归一文本的
     * 有界窗口（≤80 字符、不拆代理对）。去标签后仍无该短语时返回 null。
     */
    private static String extractBanExpirySnippet(String body) {
        String text = Jsoup.parse(body).text().toLowerCase(Locale.ROOT).replace('\u00A0', ' ');
        Matcher matcher = PATTERN_BAN_EXPIRY.matcher(text);
        if (matcher.find()) {
            String matched = matcher.group();
            // 匹配只含 ASCII 数字/单位/分隔符，按长度截断不会拆代理对。
            return matched.length() <= BAN_EXPIRY_SNIPPET_MAX_LENGTH
                    ? matched
                    : matched.substring(0, BAN_EXPIRY_SNIPPET_MAX_LENGTH);
        }
        int start = text.indexOf("ban expires in");
        if (start < 0) {
            return null;
        }
        int end = Math.min(text.length(), start + BAN_EXPIRY_SNIPPET_MAX_LENGTH);
        // Java substring 按 UTF-16 code unit 计长：截断点落在高代理上时整体舍弃该字符。
        if (end > start + 1 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        String snippet = text.substring(start, end).trim();
        return snippet.isEmpty() ? null : snippet;
    }

    public static GalleryListParser.Result getGalleryList(SiteClient.Task task, OkHttpClient okHttpClient,
                                                          String url,int mode) throws Throwable {
        String referer = SiteUrl.getReferer();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        GalleryListParser.Result result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwIfBanned(body);
            result = GalleryListParser.parse(body, mode);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        fillGalleryList(task, okHttpClient, result.galleryInfoList, url, true);

        if (code == 200 && url.equals("https://exhentai.org/") && body.isEmpty()) {
            result.customErrorString = GetText.getString(R.string.error_igneous_wrong);
        }

        return result;
    }

    // At least, GalleryInfo contain valid gid and token
    public static List<GalleryInfo> fillGalleryListByApi(SiteClient.Task task, OkHttpClient okHttpClient,
                                                         List<GalleryInfo> galleryInfoList, String referer) throws Throwable {
        // We can only request 25 items one time at most
        final int MAX_REQUEST_SIZE = 25;
        List<GalleryInfo> requestItems = new ArrayList<>(MAX_REQUEST_SIZE);
        for (int i = 0, size = galleryInfoList.size(); i < size; i++) {
            requestItems.add(galleryInfoList.get(i));
            if (requestItems.size() == MAX_REQUEST_SIZE || i == size - 1) {
                doFillGalleryListByApi(task, okHttpClient, requestItems, referer);
                requestItems.clear();
            }
        }
        return galleryInfoList;
    }

    /**
     * gdata 请求的一条 `[gid, token]`。token 可为 null（服务端会按缺失处理，
     * 该条以 `error: Key missing` 返回）。
     */
    public static final class GidToken {
        public final long gid;
        public final String token;

        public GidToken(long gid, String token) {
            this.gid = gid;
            this.token = token;
        }
    }

    /**
     * gdata 的一条元数据（[fetchGalleryMetadata] 的返回单元）。
     *
     * 与 [GalleryInfo] 的区别：不经过 [GalleryApiParser] 的「就地填充」语义，
     * 调用方自己决定哪些字段覆盖、哪些只补空。`error` 非 null 表示该条失败
     * （`Gallery not found` / token 错误），其余字段无意义。
     */
    public static final class GalleryMetadata {
        public final long gid;
        public final String error;
        public final String title;
        public final String titleJpn;
        public final String category;
        public final String uploader;
        public final long posted;
        public final float rating;
        public final int fileCount;
        /** 原始标签串（`namespace:tag`，无 namespace 时无冒号）。 */
        public final List<String> tags;
        public final boolean expunged;

        private GalleryMetadata(JSONObject g) {
            this.gid = g.optLong("gid", -1L);
            this.error = g.has("error") ? g.optString("error", null) : null;
            this.title = g.optString("title", "");
            this.titleJpn = g.optString("title_jpn", "");
            this.category = g.optString("category", "");
            this.uploader = g.optString("uploader", "");
            long posted = 0L;
            try {
                posted = Long.parseLong(g.optString("posted", "0"));
            } catch (NumberFormatException ignored) {
            }
            this.posted = posted;
            float rating = 0f;
            try {
                rating = Float.parseFloat(g.optString("rating", "0"));
            } catch (NumberFormatException ignored) {
            }
            this.rating = rating;
            this.fileCount = g.optInt("filecount", 0);
            this.expunged = g.optBoolean("expunged", false);
            JSONArray tagArray = g.optJSONArray("tags");
            List<String> tags = new ArrayList<>();
            if (tagArray != null) {
                for (int i = 0, n = tagArray.length(); i < n; i++) {
                    String tag = tagArray.optString(i, "");
                    if (!tag.isEmpty()) {
                        tags.add(tag);
                    }
                }
            }
            this.tags = tags;
        }
    }

    /**
     * Fetch the gdata payload for [gidTokenList] and return the parsed entries
     * instead of writing into GalleryInfo items.
     *
     * 存量元数据回填专用：调用方手里只有 gid + token（历史/下载行），没有
     * GalleryInfo 实体，也不希望解析器把罗马字标题覆盖掉本地存着的原文标题
     * （gdata 的 `title` 与本地 `title` 常不同源）。仍走同一分批上限（25）与同一
     * 请求构造，故 cookie jar / referer / 指纹与列表补全完全一致。
     *
     * 单条 error 只让该条带 error 返回，不抛异常（一批 25 条里一条失效不应
     * 拖垮其余 24 条）。整批传输失败才抛。
     */
    public static List<GalleryMetadata> fetchGalleryMetadata(SiteClient.Task task, OkHttpClient okHttpClient,
                                                             List<GidToken> gidTokenList, String referer) throws Throwable {
        final int MAX_REQUEST_SIZE = 25;
        List<GalleryMetadata> result = new ArrayList<>(gidTokenList.size());
        List<GidToken> requestItems = new ArrayList<>(MAX_REQUEST_SIZE);
        for (int i = 0, size = gidTokenList.size(); i < size; i++) {
            requestItems.add(gidTokenList.get(i));
            if (requestItems.size() == MAX_REQUEST_SIZE || i == size - 1) {
                result.addAll(doFetchGalleryMetadata(task, okHttpClient, requestItems, referer));
                requestItems.clear();
            }
        }
        return result;
    }

    private static List<GalleryMetadata> doFetchGalleryMetadata(SiteClient.Task task, OkHttpClient okHttpClient,
                                                                List<GidToken> gidTokenList, String referer) throws Throwable {
        JSONObject json = new JSONObject();
        json.put("method", "gdata");
        JSONArray ja = new JSONArray();
        for (GidToken pair : gidTokenList) {
            JSONArray g = new JSONArray();
            g.put(pair.gid);
            g.put(pair.token == null ? "" : pair.token);
            ja.put(g);
        }
        json.put("gidlist", ja);
        json.put("namespace", 1);
        String url = SiteUrl.getApiUrl();
        String origin = SiteUrl.getOrigin();
        logger.debug(url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(RequestBody.create(json.toString(), MEDIA_TYPE_JSON))
                .build();
        Call call = okHttpClient.newCall(request);

        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            JSONArray gmetadata = new JSONObject(body).optJSONArray("gmetadata");
            List<GalleryMetadata> result = new ArrayList<>();
            if (gmetadata != null) {
                for (int i = 0, n = gmetadata.length(); i < n; i++) {
                    JSONObject item = gmetadata.optJSONObject(i);
                    if (item != null) {
                        result.add(new GalleryMetadata(item));
                    }
                }
            }
            return result;
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    private static void doFillGalleryListByApi(SiteClient.Task task, OkHttpClient okHttpClient,
                                               List<GalleryInfo> galleryInfoList, String referer) throws Throwable {
        JSONObject json = new JSONObject();
        json.put("method", "gdata");
        JSONArray ja = new JSONArray();
        for (int i = 0, size = galleryInfoList.size(); i < size; i++) {
            GalleryInfo gi = galleryInfoList.get(i);
            JSONArray g = new JSONArray();
            g.put(gi.gid);
            g.put(gi.token);
            ja.put(g);
        }
        json.put("gidlist", ja);
        json.put("namespace", 1);
        String url = SiteUrl.getApiUrl();
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(RequestBody.create(json.toString(), MEDIA_TYPE_JSON))
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            GalleryApiParser.parse(body, galleryInfoList);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }
//    https://e-hentai.org/g/2914213/fc8bce61d9/
    public static GalleryDetail getGalleryDetail(SiteClient.Task task, OkHttpClient okHttpClient,
                                                 String url) throws Throwable {
        String referer = SiteUrl.getReferer();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwIfBanned(body);
            String html = SiteEventParse.parse(body);
            if (html != null) {
                SiteApplication.getInstance().showEventPane(html);
            }
            return GalleryDetailParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }


    public static Pair<PreviewSet, Integer> getPreviewSet(
            SiteClient.Task task, OkHttpClient okHttpClient, String url) throws Throwable {
        String referer = SiteUrl.getReferer();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwIfBanned(body);
            return Pair.create(GalleryDetailParser.parsePreviewSet(body),
                    GalleryDetailParser.parsePreviewPages(body));
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static RateGalleryParser.Result rateGallery(SiteClient.Task task,
                                                       OkHttpClient okHttpClient, long apiUid, String apiKey, long gid,
                                                       String token, float rating) throws Throwable {
        final JSONObject json = new JSONObject();
        json.put("method", "rategallery");
        json.put("apiuid", apiUid);
        json.put("apikey", apiKey);
        json.put("gid", gid);
        json.put("token", token);
        json.put("rating", (int) Math.ceil(rating * 2));
        final RequestBody requestBody = RequestBody.create(json.toString(), MEDIA_TYPE_JSON);
        String url = SiteUrl.getApiUrl();
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(requestBody)
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            return RateGalleryParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static GalleryCommentList commentGallery(SiteClient.Task task,
                                                    OkHttpClient okHttpClient, String url, String comment, String id) throws Throwable {
        FormBody.Builder builder = new FormBody.Builder();
        if (id == null) {
            builder.add("commenttext_new", comment);
        } else {
            builder.add("commenttext_edit", comment);
            builder.add("edit_comment", id);
        }
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, url, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            Document document = Jsoup.parse(body);

            Elements elements = document.select("#chd + p");
            if (elements.size() > 0) {
                throw new SiteException(elements.get(0).text());
            }

            return GalleryDetailParser.parseComments(document);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static GetEditCommentParser.Result getEditComment(SiteClient.Task task,
                                                             OkHttpClient okHttpClient, long apiUid,
                                                             String apiKey, long gid, String token,
                                                             long commentId) throws Throwable {
        final JSONObject json = new JSONObject();
        json.put("method", "geteditcomment");
        json.put("apiuid", apiUid);
        json.put("apikey", apiKey);
        json.put("gid", gid);
        json.put("token", token);
        json.put("comment_id", commentId);
        final RequestBody requestBody = RequestBody.create(json.toString(), MEDIA_TYPE_JSON);
        String url = SiteUrl.getApiUrl();
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        String origin = SiteUrl.getOrigin();
        logger.debug(url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(requestBody)
                .build();
        Call call = okHttpClient.newCall(request);

        if (task != null) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            return GetEditCommentParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static String getGalleryToken(SiteClient.Task task, OkHttpClient okHttpClient,
                                         long gid, String gtoken, int page) throws Throwable {
        JSONObject json = new JSONObject()
                .put("method", "gtoken")
                .put("pagelist", new JSONArray().put(
                        new JSONArray().put(gid).put(gtoken).put(page + 1)));
        final RequestBody requestBody = RequestBody.create(json.toString(), MEDIA_TYPE_JSON);
        String url = SiteUrl.getApiUrl();
        String referer = SiteUrl.getReferer();
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(requestBody)
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            return GalleryTokenApiParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static FavoritesParser.Result getAllFavorites(OkHttpClient okHttpClient, String url) throws Throwable {
        String referer = SiteUrl.getReferer();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        String body = null;
        Headers headers = null;
        FavoritesParser.Result result;
        int code = -1;

        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = FavoritesParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        return result;
    }

    public static FavoritesParser.Result getFavorites(SiteClient.Task task, OkHttpClient okHttpClient,
                                                      String url, boolean callApi) throws Throwable {
        String referer = SiteUrl.getReferer();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        FavoritesParser.Result result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = FavoritesParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
        fillGalleryList(task, okHttpClient, result.galleryInfoList, url, false);
        return result;
    }

    /**
     * @param dstCat -1 for delete, 0 - 9 for cloud favorite, others throw Exception
     * @param note   max 250 characters
     */
    public static Void addFavorites(SiteClient.Task task, OkHttpClient okHttpClient,
                                    long gid, String token, int dstCat, String note) throws Throwable {
        String catStr;
        if (dstCat == -1) {
            catStr = "favdel";
        } else if (dstCat >= 0 && dstCat <= 9) {
            catStr = String.valueOf(dstCat);
        } else {
            throw new SiteException("Invalid dstCat: " + dstCat);
        }
        FormBody.Builder builder = new FormBody.Builder();
        builder.add("favcat", catStr);
        builder.add("favnote", note != null ? note : "");
        // submit=Add+to+Favorites is not necessary, just use submit=Apply+Changes all the time
        builder.add("submit", "Apply Changes");
        builder.add("update", "1");
        String url = SiteUrl.getAddFavorites(gid, token);
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, url, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwException(call, code, headers, body, null);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        return null;
    }

    public static Void addFavoritesRange(SiteClient.Task task, OkHttpClient okHttpClient,
                                         long[] gidArray, String[] tokenArray, int dstCat) throws Throwable {
        AssertUtils.assertEquals(gidArray.length, tokenArray.length);
        for (int i = 0, n = gidArray.length; i < n; i++) {
            addFavorites(task, okHttpClient, gidArray[i], tokenArray[i], dstCat, null);
        }
        return null;
    }

    public static FavoritesParser.Result modifyFavorites(SiteClient.Task task, OkHttpClient okHttpClient,
                                                         String url, long[] gidArray, int dstCat, boolean callApi) throws Throwable {
        String catStr;
        if (dstCat == -1) {
            catStr = "delete";
        } else if (dstCat >= 0 && dstCat <= 9) {
            catStr = "fav" + dstCat;
        } else {
            throw new SiteException("Invalid dstCat: " + dstCat);
        }
        FormBody.Builder builder = new FormBody.Builder();
        builder.add("ddact", catStr);
        for (long gid : gidArray) {
            builder.add("modifygids[]", Long.toString(gid));
        }
        builder.add("apply", "Apply");
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, url, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        FavoritesParser.Result result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = FavoritesParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        fillGalleryList(task, okHttpClient, result.galleryInfoList, url, false);

        return result;
    }

    public static TorrentInfo[] getTorrentList(SiteClient.Task task, OkHttpClient okHttpClient,
                                                        String url, long gid, String token) throws Throwable {
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        TorrentInfo[] result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = TorrentParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        return result;
    }

    public static SiteTopListDetail getTopList(SiteClient.Task task, OkHttpClient okHttpClient,
                                             String url) throws Throwable {
        String referer = SiteUrl.getTopListUrl();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
//        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
//        logger.debug( url);
//        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        SiteTopListDetail result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            try {
                result = TopListParser.parse(body);
            } catch (LinkageError e) {
                throw new ParseException("Top list parser runtime error", body, e);
            }
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        return result;
    }

    public static Pair<String, Pair<String, String>[]> getArchiveList(SiteClient.Task task, OkHttpClient okHttpClient,
                                                                      String url, long gid, String token) throws Throwable {
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        Pair<String, Pair<String, String>[]> result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = ArchiveParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        return result;
    }

    public static ArchiverData getArchiver(SiteClient.Task task, OkHttpClient okHttpClient,
                                           String url, long gid, String token) throws Throwable {
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        ArchiverData result;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = ArchiveParser.parseArchiver(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        return result;
    }

    public static Void downloadArchive(SiteClient.Task task, OkHttpClient okHttpClient,
                                       long gid, String token, String or, String res) throws Throwable {
        if (or == null) {
            throw new SiteException("Invalid form param or: " + or);
        }
        if (res == null || res.isEmpty()) {
            throw new SiteException("Invalid res: " + res);
        }
        FormBody.Builder builder = new FormBody.Builder();
        builder.add("hathdl_xres", res);
        String url = SiteUrl.getDownloadArchive(gid, token, or);
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwException(call, code, headers, body, null);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }

        Matcher m = PATTERN_NEED_HATH_CLIENT.matcher(body);
        if (m.find()) {
            throw new NoHAtHClientException("No H@H client");
        }

        return null;
    }

    public static String downloadArchiver(
            SiteClient.Task task, OkHttpClient okHttpClient, String url, String referer, String dltype, String dlcheck)
            throws Throwable {
        if (url == null || url.length() == 0) {
            throw new SiteException("Invalid form param url: " + url);
        }
        if (referer == null || referer.length() == 0) {
            throw new SiteException("Invalid form param referer: " + referer);
        }

        String origin = SiteUrl.getOrigin();
        FormBody.Builder builder = new FormBody.Builder();
        builder.add("dltype", dltype);
        builder.add("dlcheck", dlcheck);
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            Pattern pattern = Pattern.compile("document.location = \"(.*)\"");
            Matcher m = pattern.matcher(body);
            if (!m.find()) {
                return null;
            }
            String continueUrl = m.group(1);
//            获取跳转链接
            Request requestContinue = new SiteRequestBuilder(continueUrl, origin, null)
                    .build();
            Call callContinue = okHttpClient.newCall(requestContinue);
            Response responseC = callContinue.execute();
            if (responseC.body() == null) {
                return null;
            }
            body = responseC.body().string();
            String downloadPath = ArchiveParser.parseArchiverDownloadUrl(body);
            String downloadUrl = "https://" + responseC.request().url().host() + downloadPath;
            return downloadUrl;
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            return null;
        }
    }

    private static ProfileParser.Result getProfileInternal(SiteClient.Task task,
                                                           OkHttpClient okHttpClient, String url, String referer) throws Throwable {
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            return ProfileParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static ProfileParser.Result getProfile(SiteClient.Task task,
                                                  OkHttpClient okHttpClient) throws Throwable {
        String url = SiteUrl.URL_FORUMS;
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, null).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            return getProfileInternal(task, okHttpClient, ForumsParser.parse(body), url);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static VoteCommentParser.Result voteComment(SiteClient.Task task, OkHttpClient okHttpClient,
                                                       long apiUid, String apiKey, long gid, String token, long commentId, int commentVote) throws Throwable {
        final JSONObject json = new JSONObject();
        json.put("method", "votecomment");
        json.put("apiuid", apiUid);
        json.put("apikey", apiKey);
        json.put("gid", gid);
        json.put("token", token);
        json.put("comment_id", commentId);
        json.put("comment_vote", commentVote);
        final RequestBody requestBody = RequestBody.create(json.toString(), MEDIA_TYPE_JSON);
        String url = SiteUrl.getApiUrl();
        String referer = SiteUrl.getReferer();
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(requestBody)
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            return VoteCommentParser.parse(body, commentVote);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    /**
     * @param image Must be jpeg
     */
    public static GalleryListParser.Result imageSearch(SiteClient.Task task, OkHttpClient okHttpClient,
                                                       File image, boolean uss, boolean osc, boolean se) throws Throwable {
        String imageName = image.getName();
        String fileName;
        File imageFile;
        boolean shouldDelete = false;
        if (imageName.contains(".")) {
            fileName = imageName;
            imageFile = image;
        } else {
            fileName = imageName + ".jpg";
            imageFile = new File(image.getParent()+"/"+fileName);
            FileUtils.copyFile(image,imageFile);
            shouldDelete = true;
        }
        MultipartBody.Builder builder = new MultipartBody.Builder();
        builder.setType(MultipartBody.FORM);
        // OkHttp 4.x: "file" / "submit" are not valid MIME types; MediaType.parse is
        // the only null-safe Java factory (MediaType.get would throw) and yields the
        // same null content-type the 3.x code sent for these pseudo form parts.
        builder.addPart(
                Headers.of("Content-Disposition", "form-data; name=\"sfile\"; filename=\"" + fileName + "\"; size=\"40\""),
                RequestBody.create(imageFile, MediaType.parse("file"))
        );
        if (uss) {
            builder.addPart(
                    Headers.of("Content-Disposition", "form-data; name=\"fs_similar\""),
                    RequestBody.create("on", null)
            );
        }
        if (osc) {
            builder.addPart(
                    Headers.of("Content-Disposition", "form-data; name=\"fs_covers\""),
                    RequestBody.create("on", null)
            );
        }
        if (se) {
            builder.addPart(
                    Headers.of("Content-Disposition", "form-data; name=\"fs_exp\""),
                    RequestBody.create("on", null)
            );
        }
        builder.addPart(
                Headers.of("Content-Disposition", "form-data; name=\"f_sfile\""),
                RequestBody.create("File Search", MediaType.parse("submit"))
        );
        String url = SiteUrl.getImageSearchUrl();
        String referer = SiteUrl.getReferer() + '/';
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(builder.build())
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        GalleryListParser.Result result;
        int code = -1;
        try {
            Response response = call.execute();

            logger.debug( "" + response.request().url().toString());

            code = response.code();
            if (code == 302) {
                request = new SiteRequestBuilder(response.headers().get("Location"), referer).build();
                call = okHttpClient.newCall(request);
                try {
                    response = call.execute();
                } catch (Throwable e) {
                    ExceptionUtils.throwIfFatal(e);
                    throwException(call, code, null, null, e);
                    throw e;
                }
            }
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            result = GalleryListParser.parse(body, MODE_NORMAL);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            if (shouldDelete){
                imageFile.delete();
            }
            throw e;
        }
        if (shouldDelete){
            imageFile.delete();
        }
        fillGalleryList(task, okHttpClient, result.galleryInfoList, url, true);

        return result;
    }

    public static GalleryPageParser.Result getGalleryPage(SiteClient.Task task,
                                                          OkHttpClient okHttpClient, String url, long gid, String token) throws Throwable {
        String referer = SiteUrl.getGalleryDetailUrl(gid, token);
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwIfBanned(body);
            return GalleryPageParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static GalleryPageApiParser.Result getGalleryPageApi(SiteClient.Task task,
                                                                OkHttpClient okHttpClient, long gid, int index, String pToken, String showKey, String previousPToken) throws Throwable {
        final JSONObject json = new JSONObject();
        json.put("method", "showpage");
        json.put("gid", gid);
        json.put("page", index + 1);
        json.put("imgkey", pToken);
        json.put("showkey", showKey);
        final RequestBody requestBody = RequestBody.create(json.toString(), MEDIA_TYPE_JSON);
        String url = SiteUrl.getApiUrl();
        String referer = null;
        if (index > 0 && previousPToken != null) {
            referer = SiteUrl.getPageUrl(gid, index - 1, previousPToken);
        }
        String origin = SiteUrl.getOrigin();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer, origin)
                .post(requestBody)
                .build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            throwIfBanned(body);
            return GalleryPageApiParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static UserTagList getWatchedList(SiteClient.Task task,
                                             OkHttpClient okHttpClient, String url) throws Throwable {
        if (!Settings.isLogin()) {
            return null;
        }
        logger.debug( url);
        Request request = new SiteRequestBuilder(url).build();
        Call call = okHttpClient.newCall(request);
        assert task != null;
        task.setCall(call);

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();

            return MyTagLitParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static UserTagList addTag(SiteClient.Task task, OkHttpClient okHttpClient, String url, TagPushParam param) throws Throwable {

        if (!Settings.isLogin()) {
            return null;
        }
        logger.debug( url);

        RequestBody requestBody = RequestBody.create(param.addTagParam(), MEDIA_TYPE_URLENCODED);

        Request request = new SiteRequestBuilder(url).post(requestBody).build();
        Call call = okHttpClient.newCall(request);
        assert task != null;
        task.setCall(call);

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();

            return MyTagLitParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            return null;
//            throw e;
        }

    }

    public static Response editWatchedTag() throws Throwable {
        return null;
    }

    public static UserTagList deleteWatchedTag(SiteClient.Task task, OkHttpClient okHttpClient, String url, UserTag param) throws Throwable {
        if (!Settings.isLogin()) {
            return null;
        }
        logger.debug( url);

        RequestBody requestBody = RequestBody.create(param.deleteParam(), MEDIA_TYPE_URLENCODED);

        Request request = new SiteRequestBuilder(url).post(requestBody).build();
        Call call = okHttpClient.newCall(request);
        assert task != null;
        task.setCall(call);

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();

            return MyTagLitParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            return null;
//            throw e;
        }
    }

    public static SiteNewsDetail getSiteNews(SiteClient.Task task, OkHttpClient mOkHttpClient) throws Throwable {
//        return SiteNewsParse.parse("");
        String url = SiteUrl.getSiteNewsUrl();
        Request request = new SiteRequestBuilder(url, null).build();

        Call call = mOkHttpClient.newCall(request);
        if (null != task) {
            task.setCall(call);
        }
        int code = -1;
        String body;
        Headers headers = null;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            if (response.body() == null) {
                return null;
            }
            body = response.body().string();
            return new SiteNewsDetail(body);
        } catch (IOException e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, null, e);
            e.printStackTrace();
        }

        return new SiteNewsDetail();
    }

    public static HomeDetail getHomeDetail(SiteClient.Task task, OkHttpClient okHttpClient) throws Throwable {
        String referer = SiteUrl.getReferer();
        String url = SiteUrl.getHomeUrl();
        logger.debug( url);
        Request request = new SiteRequestBuilder(url, referer).build();
        Call call = okHttpClient.newCall(request);

        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            String html = SiteEventParse.parse(body);
            if (html != null) {
                SiteApplication.getInstance().showEventPane(html);
            }
            return SiteHomeParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }

    public static HomeDetail resetLimit(SiteClient.Task task, OkHttpClient okHttpClient) throws Throwable {
        FormBody.Builder builder = new FormBody.Builder();
        builder.add("reset_imagelimit", "Reset Limit");
        String referer = SiteUrl.getReferer();
        // 重置图片额度表单位于 home.php（站点行为），首页根路径不含该表单
        String url = SiteUrl.getHost() + "home.php";
        logger.debug( url);
        FormBody formBody = builder.build();
        Request request = new SiteRequestBuilder(url, referer).post(formBody).build();
        ;
        Call call = okHttpClient.newCall(request);
        // Put call
        if (null != task) {
            task.setCall(call);
        }

        String body = null;
        Headers headers = null;
        int code = -1;
        try {
            Response response = call.execute();
            code = response.code();
            headers = response.headers();
            assert response.body() != null;
            body = response.body().string();
            String html = SiteEventParse.parse(body);
            if (html != null) {
                SiteApplication.getInstance().showEventPane(html);
            }
            return SiteHomeParser.parse(body);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throwException(call, code, headers, body, e);
            throw e;
        }
    }
}
