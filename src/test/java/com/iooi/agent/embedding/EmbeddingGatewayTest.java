package com.iooi.agent.embedding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.service.AgentMemoryService;
import com.iooi.agent.service.AgentReadOnlyTools;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Stage 4 向量网关、pgvector 字面量编解码、装配路由与语义检索工具单元测试。
 */
class EmbeddingGatewayTest {

    @Test
    void vectorLiteralCodecFormatsAndValidatesDimensions() {
        String literal = VectorLiteralCodec.toPgVectorLiteral(new float[]{0.5f, -0.25f, 1.0f}, 3);
        assertThat(literal).isEqualTo("[0.500000,-0.250000,1.000000]");

        assertThatThrownBy(() -> VectorLiteralCodec.toPgVectorLiteral(new float[]{0.1f, 0.2f}, 512))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dimension mismatch");

        assertThatThrownBy(() -> VectorLiteralCodec.toPgVectorLiteral(new float[]{Float.NaN}, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-finite");
    }

    @Test
    void stubEmbeddingGatewayRanksSemanticallyCloserChineseTextHigher() {
        StubEmbeddingGateway stub = new StubEmbeddingGateway(512);
        float[] query = stub.embedQuery("明天毕业答辩压力好大").orElseThrow();
        float[] docDefense = stub.embedDocument("用户下周二上午有毕业答辩，目前比较紧张").orElseThrow();
        float[] docCoffee = stub.embedDocument("用户平时喜欢喝冰美式和打羽毛球").orElseThrow();

        double simDefense = VectorLiteralCodec.cosineSimilarity(query, docDefense);
        double simCoffee = VectorLiteralCodec.cosineSimilarity(query, docCoffee);
        assertThat(simDefense).isGreaterThan(simCoffee);
        assertThat(query).hasSize(512);
    }

    @Test
    void embeddingGatewayConfigRoutesBetweenLocalHttpOpenAiAndStub() {
        EmbeddingGatewayConfig config = new EmbeddingGatewayConfig();

        EmbeddingGateway localHttp = config.embeddingGateway(EmbeddingProperties.defaults("http"));
        assertThat(localHttp).isInstanceOf(HttpEmbeddingGateway.class);
        assertThat(localHttp.dimension()).isEqualTo(512);

        EmbeddingGateway openAi = config.embeddingGateway(new EmbeddingProperties(
                "openai-compatible", "https://api.siliconflow.cn/v1", "sk-test", "BAAI/bge-small-zh-v1.5",
                512, 10, 0.35, 0.86, 5, true
        ));
        assertThat(openAi).isInstanceOf(OpenAiCompatibleEmbeddingGateway.class);
        assertThat(openAi.providerName()).contains("openai-compatible");

        EmbeddingGateway stub = config.embeddingGateway(EmbeddingProperties.defaults("stub"));
        assertThat(stub).isInstanceOf(StubEmbeddingGateway.class);
    }

    @Test
    void readOnlyMemoryToolDelegatesSemanticQueryAndAuditsExecution() {
        AgentMemoryService memoryService = mock(AgentMemoryService.class);
        EmotionInteractionRepository emotionRepo = mock(EmotionInteractionRepository.class);
        when(memoryService.searchActiveMemories(42L, "答辩", 5)).thenReturn(List.of(
                new MemorySearchItemResponse(9L, "episodic", "用户下周二毕业答辩", 0.84, MemorySearchItemResponse.STRATEGY_VECTOR)
        ));

        AgentReadOnlyTools tools = new AgentReadOnlyTools(42L, false, emotionRepo, memoryService);
        String result = tools.queryUserMemories("答辩");

        assertThat(result).contains("近况").contains("0.84").contains("用户下周二毕业答辩");
        assertThat(tools.getAuditRecords()).hasSize(1);
        assertThat(tools.getAuditRecords().get(0).name()).isEqualTo(AgentReadOnlyTools.TOOL_USER_MEMORIES);
        assertThat(tools.getAuditRecords().get(0).status()).isEqualTo("ok");
    }
}
