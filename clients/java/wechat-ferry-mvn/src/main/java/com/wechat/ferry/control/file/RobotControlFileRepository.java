package com.wechat.ferry.control.file;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.time.Instant;
import java.util.List;

public interface RobotControlFileRepository extends MongoRepository<RobotControlFile, String> {

    List<RobotControlFile> findByExpiresAtBefore(Instant expiresAt);
}
