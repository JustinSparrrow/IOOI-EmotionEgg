package com.iooi.agent.repository;

import com.iooi.agent.entity.VoiceProfileEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 自定义声纹库数据访问接口。
 */
public interface VoiceProfileRepository extends JpaRepository<VoiceProfileEntity, Long> {

    List<VoiceProfileEntity> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);

    Optional<VoiceProfileEntity> findByIdAndUserId(Long id, Long userId);

    boolean existsByUserIdAndName(Long userId, String name);

    boolean existsByUserIdAndNameAndIdNot(Long userId, String name, Long id);
}
