package com.kant.cardhub;

import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class CardhubApplication {

	public static void main(String[] args) {
		// Use the same artifact for a one-off migration task without starting HTTP or workers.
		if ("true".equalsIgnoreCase(System.getenv("CARDHUB_MIGRATE_ONLY"))) {
			String url = required("DB_URL");
			if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("PostgreSQL is required");
			Flyway schema = Flyway.configure()
					.dataSource(url, required("DB_USERNAME"), required("DB_PASSWORD"))
					.locations("classpath:db/migration").cleanDisabled(true).load();
			schema.migrate();
			schema.validate();
			return;
		}
		SpringApplication.run(CardhubApplication.class, args);
	}

	private static String required(String key) {
		String value = System.getenv(key);
		if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
		return value;
	}

}
