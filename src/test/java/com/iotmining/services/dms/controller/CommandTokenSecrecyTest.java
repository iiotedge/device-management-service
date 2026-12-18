package com.iotmining.services.dms.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.AppenderBase;
import com.iotmining.services.dms.support.CameraIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;

/** Sends command tokens in every way, good and bad, with all logs on, and looks for them in everything that comes out. */
class CommandTokenSecrecyTest extends CameraIntegrationTest {

    /** Part of every token sent here. */
    private static final String MARK = "TOKENMARK";

    private final Queue<String> logs = new ConcurrentLinkedQueue<>();
    private final StringBuilder answers = new StringBuilder();
    private final Map<Logger, Level> levels = new HashMap<>();
    private final Queue<Appender<ILoggingEvent>> detached = new ConcurrentLinkedQueue<>();

    private final AppenderBase<ILoggingEvent> collector = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            logs.add(event.getLoggerName() + " " + event.getFormattedMessage()
                    + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy())));
        }
    };

    private final UUID tenant = UUID.randomUUID();
    private final String admin = token(tenant, "ROLE_ADMIN");

    @BeforeEach
    void collectAllLogs() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        collector.setContext(root.getLoggerContext());
        collector.start();
        root.addAppender(collector);
        // The console stays as it is; only the collector sees the details.
        root.iteratorForAppenders().forEachRemaining(appender -> {
            if (appender != collector) {
                root.detachAppender(appender);
                detached.add(appender);
            }
        });
        for (String name : List.of(Logger.ROOT_LOGGER_NAME, "com.iotmining", "org.springframework", "org.hibernate",
                "org.apache", "com.fasterxml")) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            levels.put(logger, logger.getLevel());
            logger.setLevel(Level.TRACE);
        }
    }

    @AfterEach
    void restoreLogs() {
        levels.forEach(Logger::setLevel);
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        detached.forEach(root::addAppender);
        root.detachAppender(collector);
        collector.stop();
    }

    private Answer send(String method, String path, String token, Object body, int expected) {
        Answer answer = call(method, path, token, body);
        assertThat(answer.status()).as("%s %s: %s", method, path, answer.body()).isEqualTo(expected);
        answers.append(answer.body()).append('\n');
        return answer;
    }

    @Test
    void theTokenAppearsInNoAnswerAndNoLog() {
        Map<String, Object> camera = with(camera(), "commandToken", MARK + "-first");
        UUID id = platformId(send("POST", CAMERAS, admin, camera, 201));
        send("POST", CAMERAS, admin, with(camera, "commandToken", MARK + "-second"), 200);
        send("PUT", streaming(id), admin, with(camera, "commandToken", MARK + "-third"), 200);

        // refused: role, owner, conflict, rules, unreadable in several ways
        send("POST", CAMERAS, token(tenant, "ROLE_USER"), camera, 403);
        send("POST", CAMERAS, token(UUID.randomUUID(), "ROLE_ADMIN"), camera, 409);
        send("PUT", streaming(id), token(UUID.randomUUID(), "ROLE_ADMIN"), camera, 404);
        send("POST", CAMERAS, admin, with(camera, "commandToken", MARK + " with space"), 422);
        send("POST", CAMERAS, admin, with(camera, "groupId", MARK + "/" + MARK), 422);
        send("POST", CAMERAS, admin, with(camera, "lanWhep", Map.of("host", MARK, "port", 1)), 422);
        send("POST", CAMERAS, admin, with(camera, "subStream", MARK), 400);
        send("POST", CAMERAS, admin, "{\"commandToken\":" + MARK + "}", 400);
        send("POST", CAMERAS, admin, "{\"commandToken\":\"" + MARK, 400);
        send("POST", CAMERAS, admin, MARK, 400);

        // everything that shows the camera afterwards
        send("GET", streaming(id), admin, null, 200);
        send("GET", "/api/v1/devices/" + id, admin, null, 200);
        send("GET", "/api/v1/devices/" + id + "/identity", admin, null, 200);
        send("GET", "/api/v1/devices?tenantId=" + tenant, admin, null, 200);
        send("GET", "/api/v1/devices/search?tenantId=" + tenant, admin, null, 200);
        send("GET", "/api/v1/devices/export?tenantId=" + tenant, token(tenant, "ROLE_SUPER_ADMIN"), null, 200);
        answers.append(internal("/internal/v1/cameras/" + id + "/streaming").body());
        answers.append(internal("/internal/v1/cameras/resolve?groupId=" + camera.get("groupId")
                + "&nodeId=gate-1&firmwareId=" + camera.get("firmwareId")).body());
        send("DELETE", streaming(id), admin, null, 204);

        assertThat(answers.toString()).contains("commandTokenEnc", "hasCommandToken").doesNotContain(MARK);
        assertThat(logs).as("the collector works").anyMatch(line -> line.contains("[Camera] created"))
                .anyMatch(line -> line.startsWith("org.hibernate.orm.jdbc.bind"))
                .anyMatch(line -> line.startsWith("org.springframework.web"));
        assertThat(logs).noneMatch(line -> line.contains(MARK));
        // Last, because this query itself is logged.
        assertThat(storedRowsWith(MARK)).isZero();
    }

    private int storedRowsWith(String text) {
        return count("select (select count(*) from camera_streaming c where c::text like ?)"
                + " + (select count(*) from devices d where d::text like ?)"
                + " + (select count(*) from device_identity i where i::text like ?)",
                "%" + text + "%", "%" + text + "%", "%" + text + "%");
    }
}
