package com.iooi.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import org.springframework.stereotype.Service;

/**
 * 硬件设备一次性凭证（Device Token）的生成、格式预校验与 SHA-256 摘要计算服务。
 *
 * <p>安全设计要点：
 * <ul>
 *   <li>使用密码学安全随机数 {@link SecureRandom} 生成 32 字节（256-bit）熵源，编码为 {@code egg_<64位hex>}。</li>
 *   <li>明文凭证仅在绑定设备时返回一次；服务端持久化层只存其 64 位 SHA-256 十六进制摘要。</li>
 *   <li>即使数据库被拖库，攻击者也无法从 SHA-256 摘要反推出原始 {@code egg_...} 凭证。</li>
 * </ul>
 */
@Service
public class DeviceTokenService {

    public static final String TOKEN_PREFIX = "egg_";
    private static final int RANDOM_BYTE_LENGTH = 32;
    private static final int HEX_DIGEST_LENGTH = 64;
    private static final int EXPECTED_RAW_TOKEN_LENGTH = TOKEN_PREFIX.length() + RANDOM_BYTE_LENGTH * 2;

    private static final HexFormat HEX_FORMAT = HexFormat.of();
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * 生成一条全新的设备明文凭证（格式：{@code egg_<64位小写hex>}，总长 68 字符）。
     */
    public String generateRawToken() {
        byte[] randomBytes = new byte[RANDOM_BYTE_LENGTH];
        secureRandom.nextBytes(randomBytes);
        return TOKEN_PREFIX + HEX_FORMAT.formatHex(randomBytes);
    }

    /**
     * 计算设备明文凭证的 SHA-256 十六进制摘要（固定 64 位小写 hex），用于入库与鉴权比对。
     */
    public String hashToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("Device token must not be blank");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            String hex = HEX_FORMAT.formatHex(hashed);
            if (hex.length() != HEX_DIGEST_LENGTH) {
                throw new IllegalStateException("Unexpected SHA-256 hex length: " + hex.length());
            }
            return hex;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm not available", ex);
        }
    }

    /**
     * 快速校验字符串是否符合 {@code egg_<64位hex>} 格式。
     *
     * <p>用于过滤器前置拦截明显非法的 Token，避免无效请求击穿到数据库查询。
     */
    public boolean isValidFormat(String rawToken) {
        if (rawToken == null || rawToken.length() != EXPECTED_RAW_TOKEN_LENGTH) {
            return false;
        }
        if (!rawToken.startsWith(TOKEN_PREFIX)) {
            return false;
        }
        for (int i = TOKEN_PREFIX.length(); i < rawToken.length(); i++) {
            char c = rawToken.charAt(i);
            boolean isHex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!isHex) {
                return false;
            }
        }
        return true;
    }
}
