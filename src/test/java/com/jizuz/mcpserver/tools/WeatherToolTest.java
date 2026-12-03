package com.jizuz.mcpserver.tools;

import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 天气工具测试（spec: tool-failure-semantics 异常三档 + 正常响应格式 + city 参数语义）。
 *
 * <p>mock RestTemplate 验证：网络/超时 → isError 可用性降级文案；
 * 响应体非法 JSON → isError 数据异常文案；正常响应 → 结果文本格式；
 * city 空白 → 参数语义异常（-32602）；其他 RuntimeException 上抛（不再 catch 一把抓）。
 */
class WeatherToolTest {

    private static final String API_URL = "https://wttr.in/%s?format=j1&lang=zh";

    private RestTemplate restTemplate;
    private WeatherTool tool;

    @BeforeEach
    void setUp() {
        restTemplate = mock(RestTemplate.class);
        tool = new WeatherTool(restTemplate, API_URL);
    }

    @Test
    @DisplayName("网络异常（超时/不可达）→ isError=true 可用性降级文案")
    void networkFailureReturnsIsErrorWithAvailabilityMessage() {
        when(restTemplate.getForObject(anyString(), eq(String.class)))
                .thenThrow(new ResourceAccessException("Connection timed out"));

        Object result = tool.queryWeather("北京");

        McpSchema.CallToolResult r = assertInstanceOf(McpSchema.CallToolResult.class, result);
        assertTrue(Boolean.TRUE.equals(r.isError()), "网络故障应返回 isError=true");
        String text = ((McpSchema.TextContent) r.content().get(0)).text();
        assertThat(text).contains("不要编造").contains("网络超时或服务不可达");
    }

    @Test
    @DisplayName("响应体非法 JSON → isError=true 数据异常文案")
    void malformedJsonReturnsIsErrorWithDataMessage() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn("not-json{{{");

        Object result = tool.queryWeather("北京");

        McpSchema.CallToolResult r = assertInstanceOf(McpSchema.CallToolResult.class, result);
        assertTrue(Boolean.TRUE.equals(r.isError()), "数据异常应返回 isError=true");
        String text = ((McpSchema.TextContent) r.content().get(0)).text();
        assertThat(text).contains("不要编造").contains("数据异常");
    }

    @Test
    @DisplayName("正常响应 → 结果文本格式断言")
    void normalResponseRendersText() {
        when(restTemplate.getForObject(anyString(), eq(String.class)))
                .thenReturn("{\"current_condition\":[{\"weatherDesc\":[{\"value\":\"晴\"}],"
                        + "\"temp_C\":\"25\",\"windspeedKmph\":\"10\",\"humidity\":\"60\"}]}");

        Object result = tool.queryWeather("北京");

        String text = assertInstanceOf(String.class, result, "成功路径返回 String 文本");
        assertThat(text).contains("北京").contains("晴").contains("25")
                .contains("10").contains("60");
    }

    @Test
    @DisplayName("city 空白抛参数语义异常（-32602），不发起 HTTP 调用")
    void blankCityThrowsInvalidParam() {
        assertThatThrownBy(() -> tool.queryWeather("  "))
                .isInstanceOf(IllegalArgumentException.class);
        verify(restTemplate, never()).getForObject(anyString(), eq(String.class));
    }
}
