package com.gofu.cloud.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private Gemini gemini = new Gemini();
    private Veo veo = new Veo();
    private Volcengine volcengine = new Volcengine();
    private DingTalk dingtalk = new DingTalk();
    private GptImage gptImage = new GptImage();
    private Paths paths = new Paths();
    private Api api = new Api();
    private Proxy proxy = new Proxy();
    private Cos cos = new Cos();
    private Auth auth = new Auth();
    private Qwen qwen = new Qwen();

    public Gemini getGemini() { return gemini; }
    public void setGemini(Gemini gemini) { this.gemini = gemini; }
    public Veo getVeo() { return veo; }
    public void setVeo(Veo veo) { this.veo = veo; }
    public Volcengine getVolcengine() { return volcengine; }
    public void setVolcengine(Volcengine volcengine) { this.volcengine = volcengine; }
    public DingTalk getDingtalk() { return dingtalk; }
    public void setDingtalk(DingTalk dingtalk) { this.dingtalk = dingtalk; }
    public GptImage getGptImage() { return gptImage; }
    public void setGptImage(GptImage gptImage) { this.gptImage = gptImage; }
    public Cos getCos() { return cos; }
    public void setCos(Cos cos) { this.cos = cos; }
    public Auth getAuth() { return auth; }
    public void setAuth(Auth auth) { this.auth = auth; }
    public Paths getPaths() { return paths; }
    public void setPaths(Paths paths) { this.paths = paths; }
    public Api getApi() { return api; }
    public void setApi(Api api) { this.api = api; }
    public Proxy getProxy() { return proxy; }
    public void setProxy(Proxy proxy) { this.proxy = proxy; }
    public Qwen getQwen() { return qwen; }
    public void setQwen(Qwen qwen) { this.qwen = qwen; }

    public static class Gemini {
        private String apiKey;
        private String model = "gemini-2.0-flash-preview-image-generation";
        /** 文本分析端点（OpenAI 兼容代理），用于 /v1/chat/completions */
        private String baseUrl = "https://api.linapi.net";
        /** 图像生成端点（Google native），用于 {model}:generateContent */
        private String imageBaseUrl = "https://generativelanguage.googleapis.com/v1beta/models/";

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getImageBaseUrl() { return imageBaseUrl; }
        public void setImageBaseUrl(String imageBaseUrl) { this.imageBaseUrl = imageBaseUrl; }
    }

    public static class Veo {
        private String model = "veo-3.1-generate-preview";
        private int durationSeconds = 8;
        private String resolution = "720p";
        private boolean generateAudio = true;

        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getDurationSeconds() { return durationSeconds; }
        public void setDurationSeconds(int durationSeconds) { this.durationSeconds = durationSeconds; }
        public String getResolution() { return resolution; }
        public void setResolution(String resolution) { this.resolution = resolution; }
        public boolean isGenerateAudio() { return generateAudio; }
        public void setGenerateAudio(boolean generateAudio) { this.generateAudio = generateAudio; }
    }

    public static class Volcengine {
        private String apiKey;
        private String baseUrl = "https://ark.cn-beijing.volces.com/api/v3";
        private String model = "doubao-seedance-2-0-260128";

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
    }

    public static class DingTalk {
        private String appKey;
        private String appSecret;
        private String appUuid;
        private String sheetId;

        public String getAppKey() { return appKey; }
        public void setAppKey(String appKey) { this.appKey = appKey; }
        public String getAppSecret() { return appSecret; }
        public void setAppSecret(String appSecret) { this.appSecret = appSecret; }
        public String getAppUuid() { return appUuid; }
        public void setAppUuid(String appUuid) { this.appUuid = appUuid; }
        public String getSheetId() { return sheetId; }
        public void setSheetId(String sheetId) { this.sheetId = sheetId; }
    }

    public static class Paths {
        private String referenceDir = "./大参考";
        private String outputDir = "./生成结果";
        private String tempOutputDir = "./.temp-output";
        // Phase 2：历史记录用的参考图归档目录。生图时把 ref 图复制一份到这里，DB 存路径，
        // 用户在历史 UI 点"重生"时能找到原参考图；只在用户手动删除历史条目时才清理。
        // 不参与 .temp-output 的 2h TTL 清理。
        private String historyRefsDir = "./.history-refs";
        private String configFile = "./config.json";
        private String promptsDir = "./prompts";
        // 打包态由 electron 经 -Dapp.paths.user-data-dir=... 注入；源码态留空则 fallback "./"
        // 导入工具写到 ${userDataDir}/data/categories/，前端按 file:${userDataDir}/ 优先 serve
        private String userDataDir = "./";

        public String getReferenceDir() { return referenceDir; }
        public void setReferenceDir(String referenceDir) { this.referenceDir = referenceDir; }
        public String getOutputDir() { return outputDir; }
        public void setOutputDir(String outputDir) { this.outputDir = outputDir; }
        public String getTempOutputDir() { return tempOutputDir; }
        public void setTempOutputDir(String tempOutputDir) { this.tempOutputDir = tempOutputDir; }
        public String getHistoryRefsDir() { return historyRefsDir; }
        public void setHistoryRefsDir(String historyRefsDir) { this.historyRefsDir = historyRefsDir; }
        public String getConfigFile() { return configFile; }
        public void setConfigFile(String configFile) { this.configFile = configFile; }
        public String getPromptsDir() { return promptsDir; }
        public void setPromptsDir(String promptsDir) { this.promptsDir = promptsDir; }
        public String getUserDataDir() { return userDataDir; }
        public void setUserDataDir(String userDataDir) { this.userDataDir = userDataDir; }
    }

    public static class Api {
        private int delaySeconds = 2;
        private int timeoutSeconds = 75;
        private int maxRetries = 2;
        private int maxConcurrent = 6;

        public int getDelaySeconds() { return delaySeconds; }
        public void setDelaySeconds(int delaySeconds) { this.delaySeconds = delaySeconds; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
        public int getMaxConcurrent() { return maxConcurrent; }
        public void setMaxConcurrent(int maxConcurrent) { this.maxConcurrent = maxConcurrent; }
    }

    public static class Proxy {
        /** 代理主机，留空则跟随系统代理；填写则强制使用指定代理 */
        private String host = "";
        private int port = 8086;

        public String getHost() { return host; }
        public void setHost(String host) { this.host = host; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }

        public boolean isEnabled() { return host != null && !host.isBlank(); }
    }

    public static class GptImage {
        private java.util.List<String> apiKeys = new java.util.ArrayList<>();
        private String baseUrl = "https://api.linapi.net";
        private java.util.Map<String, String> keyBaseUrls = new java.util.LinkedHashMap<>();
        /**
         * 生图模型（08.14 提成配置，原来硬编码在 GptImageAgent 三处）。
         * 默认 gpt-image-2 = 保持原行为；换 Nano Banana Pro 填 gemini-3-pro-image-preview。
         * ⚠️ 换模型时 {@code endpointStyle} 也要跟着改（两者走的接口不同，见下）。
         */
        private String model = "gpt-image-2";
        /**
         * 接口风格：{@code edits} 走 /v1/images/edits（multipart，gpt-image-2 用这个）；
         * {@code chat} 走 /v1/chat/completions（图片 base64 塞消息里，Gemini 系用这个）。
         *
         * <p>08.14 实测（中转站 api.linapi.net）：
         * <ul>
         *   <li>{@code gemini-3-pro-image-preview} 打 /v1/images/edits → <b>500</b>
         *       "not supported model for image generation, only imagen models are supported"</li>
         *   <li>同模型打 /v1/chat/completions → <b>200</b>，图片以
         *       {@code ![image](data:image/jpeg;base64,...)} 形式在 message.content 里</li>
         * </ul>
         * 所以这不是可选项而是必配项：模型与接口风格必须成对设置。
         */
        private String endpointStyle = "edits";

        public java.util.List<String> getApiKeys() { return apiKeys; }
        public void setApiKeys(java.util.List<String> apiKeys) { this.apiKeys = apiKeys; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public java.util.Map<String, String> getKeyBaseUrls() { return keyBaseUrls; }
        public void setKeyBaseUrls(java.util.Map<String, String> keyBaseUrls) { this.keyBaseUrls = keyBaseUrls; }
        public String getModel() { return (model == null || model.isBlank()) ? "gpt-image-2" : model.trim(); }
        public void setModel(String model) { this.model = model; }
        public String getEndpointStyle() { return (endpointStyle == null || endpointStyle.isBlank()) ? "edits" : endpointStyle.trim(); }
        public void setEndpointStyle(String endpointStyle) { this.endpointStyle = endpointStyle; }
        /** true = 走 /v1/chat/completions（Gemini 系）。 */
        public boolean isChatStyle() { return "chat".equalsIgnoreCase(getEndpointStyle()); }
    }

    public static class Cos {
        private String secretId = "";
        private String secretKey = "";
        private String region = "ap-guangzhou";
        private String bucket = "graduation-project-1416091844";
        // 公开读的桶：专放回传快麦的白底图(快麦要永久公网URL)。留空则回退主桶。
        private String publicBucket = "";

        public String getSecretId() { return secretId; }
        public void setSecretId(String secretId) { this.secretId = secretId; }
        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String secretKey) { this.secretKey = secretKey; }
        public String getRegion() { return region; }
        public void setRegion(String region) { this.region = region; }
        public String getBucket() { return bucket; }
        public void setBucket(String bucket) { this.bucket = bucket; }
        public String getPublicBucket() { return (publicBucket == null || publicBucket.isBlank()) ? bucket : publicBucket; }
        public void setPublicBucket(String publicBucket) { this.publicBucket = publicBucket; }

        public boolean isEnabled() { return secretId != null && !secretId.isBlank()
                                         && secretKey != null && !secretKey.isBlank(); }
    }

    public static class Auth {
        private String password = "123456";

        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
    }

    public static class Qwen {
        private String apiKey = "";
        private String model = "qwen-vl-max";
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        public boolean isEnabled() { return apiKey != null && !apiKey.isBlank(); }
    }
}
