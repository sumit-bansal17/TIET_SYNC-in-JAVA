package edu.tiet.sync;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class App {
    public static void main(String[] args) {
        Config config = new Config();
        if (args.length == 1 && args[0].startsWith("--db=")) {
            try (Database db = new Database(config)) {
                db.migrate();
                switch (args[0].substring(5)) {
                    case "migrate" -> {}
                    case "seed-demo" -> new Seed(db, config).demo();
                    case "seed-prod" -> new Seed(db, config).production();
                    default -> throw new IllegalArgumentException("Expected migrate, seed-demo or seed-prod");
                }
            }
            return;
        }
        SpringApplication application = new SpringApplication(App.class);
        application.setDefaultProperties(Map.of(
            "server.port", config.port(),
            "logging.level.edu.tiet.sync", config.logLevel(),
            "spring.servlet.multipart.max-file-size", config.uploadLimit() + "B"
        ));
        application.run(args);
    }

    @Bean Config config() { return new Config(); }

    @Bean Database database(Config config) {
        return new Database(config);
    }
}
