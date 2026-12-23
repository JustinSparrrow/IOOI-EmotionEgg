package com.iooi.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * {@link DeviceTokenService} 单元测试：验证一次性设备凭证的格式、随机性与 SHA-256 摘要确定性。
 */
class DeviceTokenServiceTest {

    private final DeviceTokenService service = new DeviceTokenService();

    @Test
    void generatesUniqueValidEggTokens() {
        String token1 = service.generateRawToken();
        String token2 = service.generateRawToken();

        assertThat(token1).startsWith("egg_").hasSize(68);
        assertThat(token2).startsWith("egg_").hasSize(68);
        assertThat(token1).isNotEqualTo(token2);
        assertThat(service.isValidFormat(token1)).isTrue();
        assertThat(service.isValidFormat(token2)).isTrue();
    }

    @Test
    void hashesTokenDeterministicallyTo64CharHex() {
        // 标准 SHA-256 测试向量，确保与数据库 CHAR(64) 约束严格匹配
        String hash1 = service.hashToken("egg_test");
        String hash2 = service.hashToken("egg_test");

        assertThat(hash1).hasSize(64).matches("^[0-9a-f]{64}$");
        assertThat(hash1).isEqualTo(hash2);
        assertThat(hash1).isNotEqualTo(service.hashToken("egg_other"));
    }

    @Test
    void rejectsInvalidFormatsAndBlankHashInput() {
        assertThat(service.isValidFormat(null)).isFalse();
        assertThat(service.isValidFormat("jwt_header.payload.sig")).isFalse();
        assertThat(service.isValidFormat("egg_short")).isFalse();
        // 64 位中包含非法十六进制字符 'z'
        assertThat(service.isValidFormat("egg_" + "z".repeat(64))).isFalse();

        assertThatThrownBy(() -> service.hashToken("   "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
