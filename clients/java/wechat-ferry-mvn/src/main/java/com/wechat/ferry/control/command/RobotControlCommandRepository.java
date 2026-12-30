package com.wechat.ferry.control.command;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface RobotControlCommandRepository extends MongoRepository<RobotControlCommand, String> {

    Optional<RobotControlCommand> findByClientIdAndIdempotencyKey(String clientId, String idempotencyKey);

    List<RobotControlCommand> findByClientIdAndTerminalFalse(String clientId);

}
