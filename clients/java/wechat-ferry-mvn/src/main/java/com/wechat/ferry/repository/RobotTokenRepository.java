package com.wechat.ferry.repository;

import com.wechat.ferry.entity.document.RobotToken;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RobotTokenRepository extends MongoRepository<RobotToken, String> {

    Optional<RobotToken> findByToken(String token);

    boolean existsByToken(String token);

    List<RobotToken> findByEnabledTrueAndExpiresAtLessThanEqual(Instant expiresAt);
}
