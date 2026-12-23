package com.iooi.common.security;

import java.util.Optional;

/**
 * 设备凭证认证端口接口（解耦 {@code common.security} 与 {@code device} 业务仓储层）。
 *
 * <p>过滤器只依赖本接口完成“明文凭证 → 已认证设备主体”的转换，便于安全层独立演进与切片测试。
 */
@FunctionalInterface
public interface DeviceTokenAuthenticator {

    /**
     * 根据请求头中的原始设备凭证（{@code egg_...}）校验设备有效性。
     *
     * @param rawToken 请求头中的明文设备凭证
     * @return 若格式合法、库中存在且未被撤销则返回 {@link DevicePrincipal}，否则返回空
     */
    Optional<DevicePrincipal> authenticate(String rawToken);
}
