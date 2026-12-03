package com.jizuz.mcpserver.tools;

import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 天气查询 MCP 工具（spec: tool-failure-semantics / tool-governance-metadata）。
 *
 * <p><b>超时预算钳制</b>：connect / read 均显式配置（默认 1000ms / 3000ms，可配置、
 * 环境变量可覆盖），对齐 {@code RagEngineClient} 客户端构建模式——替换此前
 * {@code new RestTemplate()} 无超时导致的「无限挂起」。
 *
 * <p><b>异常三档</b>（删除历史 {@code catch (Exception)} 一把抓）：
 * <ul>
 *   <li>{@link RestClientException}（网络/超时/不可达）→ isError=true 可用性降级文案；</li>
 *   <li>{@link JSONException}（响应体非法 JSON，下游契约破坏）→ isError=true 数据异常文案；</li>
 *   <li>city 空白 → {@link IllegalArgumentException}（Dispatcher 转译 -32602）；</li>
 *   <li>其他 RuntimeException → 上抛走 Dispatcher 内部错误档（不吞异常）。</li>
 * </ul>
 */
@Slf4j
@Component
public class WeatherTool {

    private final RestTemplate restTemplate;
    private final String weatherApiUrl;

    @Autowired
    public WeatherTool(RestTemplateBuilder restTemplateBuilder,
                       @Value("${weather.api-url}") String weatherApiUrl,
                       @Value("${weather.connect-timeout-millis:1000}") int connectTimeoutMillis,
                       @Value("${weather.read-timeout-millis:3000}") int readTimeoutMillis) {
        this(buildTimeoutRestTemplate(restTemplateBuilder, connectTimeoutMillis, readTimeoutMillis),
                weatherApiUrl);
    }

    /** 单测直传 mock RestTemplate 用。 */
    WeatherTool(RestTemplate restTemplate, String weatherApiUrl) {
        this.restTemplate = restTemplate;
        this.weatherApiUrl = weatherApiUrl;
    }

    /** 对齐 RagEngineClient 构建模式：SimpleClientHttpRequestFactory 显式 connect/read 超时。 */
    private static RestTemplate buildTimeoutRestTemplate(RestTemplateBuilder builder,
                                                         int connectTimeoutMillis,
                                                         int readTimeoutMillis) {
        return builder.requestFactory(() -> {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(connectTimeoutMillis);
            factory.setReadTimeout(readTimeoutMillis);
            return factory;
        }).build();
    }

    /**
     * MCP工具：查询实时天气（显式声明 get_weather，与其余工具 snake_case 命名统一）。
     * readOnlyHint=true：只读查询。
     */
    @McpTool(
            name = "get_weather",
            description = "根据城市名称查询实时天气，返回温度、天气状况、风力、湿度等信息",
            annotations = @McpTool.McpAnnotations(
                    readOnlyHint = true,
                    destructiveHint = false,
                    idempotentHint = true
            )
    )
    @GatewayTool(category = ToolCategories.WEATHER)
    public Object queryWeather(@McpToolParam(description = "城市中文名，例如：北京、上海、广州") String city) {
        if (city == null || city.isBlank()) {
            // 参数语义错误 → 抛出由 Dispatcher 转译 -32602（调用方错误归调用方错误码）
            throw new IllegalArgumentException("城市名称不能为空");
        }
        log.info("WeatherTool queryWeather start, city: {}", city);
        String url = String.format(weatherApiUrl, city);
        String res;
        try {
            res = restTemplate.getForObject(url, String.class);
        } catch (RestClientException e) {
            // 网络故障（超时/不可达/连接重置）→ isError 可用性降级文案（超时预算钳制最坏 ~4s）
            log.error("WeatherTool queryWeather network failed, city: {}", city, e);
            return unavailable("网络超时或服务不可达");
        }
        try {
            JSONObject json = JSONObject.parseObject(res);

            JSONObject current = json.getJSONArray("current_condition").getJSONObject(0);
            String weatherDesc = current.getJSONArray("weatherDesc").getJSONObject(0).getString("value");
            String temp = current.getString("temp_C");
            String wind = current.getString("windspeedKmph");
            String humidity = current.getString("humidity");

            log.info("WeatherTool queryWeather finish, weather: {}, temp: {}, wind: {}, humidity: {}",
                    weatherDesc, temp, wind, humidity);

            return String.format("【%s天气】天气状况：%s，温度：%s℃，风速：%skm/h，湿度：%s%%",
                    city, weatherDesc, temp, wind, humidity);
        } catch (JSONException e) {
            // 响应体非法 JSON（下游契约破坏）→ isError 数据异常档
            log.error("WeatherTool queryWeather malformed response, city: {}", city, e);
            return unavailable("天气服务返回数据异常");
        }
        // 其他 RuntimeException 不吞：上抛走 Dispatcher 内部错误档（error 日志全量堆栈）
    }

    /**
     * 统一降级文案（spec: tool-failure-semantics 输出定义）：
     * 「{工具中文名}暂不可用（{原因摘要}）。请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。」
     */
    private static McpSchema.CallToolResult unavailable(String reason) {
        return McpSchema.CallToolResult.builder()
                .isError(true)
                .addTextContent("天气查询暂不可用（" + reason + "）。"
                        + "请如实告知用户当前无法提供该能力，建议稍后重试；不要编造结果。")
                .build();
    }
}

