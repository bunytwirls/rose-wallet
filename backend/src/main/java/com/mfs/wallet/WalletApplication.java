package com.mfs.wallet;

import java.time.Clock;
import java.util.Objects;

import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class WalletApplication {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    public static void main(String[] args) {
        if (args.length == 1 && "--migrate-only".equals(args[0])) {
            Flyway.configure()
                    .dataSource(Objects.requireNonNull(System.getenv("WALLET_DB_URL")), "wallet_migrator",
                            Objects.requireNonNull(System.getenv("WALLET_MIGRATION_PASSWORD")))
                    .defaultSchema("wallet")
                    .createSchemas(false)
                    .load().migrate();
            return;
        }
        SpringApplication.run(WalletApplication.class, args);
    }
}
