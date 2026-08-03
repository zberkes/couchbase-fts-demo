package zoli.couchbaseftsdemo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CouchbaseFtsDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(CouchbaseFtsDemoApplication.class, args);
    }

}
