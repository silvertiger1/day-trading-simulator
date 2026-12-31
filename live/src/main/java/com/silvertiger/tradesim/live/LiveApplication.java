package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.persistence.Database;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;

/** The trading screen's server. Listens on this computer only; see application.properties. */
@SpringBootApplication
public class LiveApplication {

    public static void main(String[] args) {
        SpringApplication.run(LiveApplication.class, args);
    }

    @Bean DataSource database() { return Database.fromEnvironment(); }

    @Bean(destroyMethod = "close")
    LiveSessions liveSessions(DataSource database, SimpMessagingTemplate messages,
                              @Value("${tradesim.practice-minutes:30}") int practiceMinutes) {
        LiveSessions sessions = new LiveSessions(database, v -> messages.convertAndSend("/topic/accounts/" + v.accountId(), v));
        try {
            sessions.prepare(practiceMinutes);
        } catch (SQLException e) {
            throw new IllegalStateException("Can't use the database. Is it running? Start it with: docker compose up -d --wait", e);
        }
        return sessions;
    }
}
