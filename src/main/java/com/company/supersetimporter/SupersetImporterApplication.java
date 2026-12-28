package com.company.supersetimporter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.time.Duration;

@SpringBootApplication
public class SupersetImporterApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SupersetImporterApplication.class);
        boolean portable = PortableSupport.isPortable();
        if (portable) {
            app.setHeadless(false);
            app.setAdditionalProfiles("portable");
            app.addListeners(new PortableSupport.BrowserOpenListener());
        }
        try {
            if (portable) {
                PortableSupport.configureDataDir();
                if (!PortableSupport.acquireSingleInstanceLock()) {
                    int port = PortableSupport.resolvePort(args);
                    PortableSupport.waitForServer(port, Duration.ofSeconds(20));
                    PortableSupport.openBrowser("http://127.0.0.1:" + port + "/");
                    return;
                }
            }
            app.run(args);
        } catch (RuntimeException | Error e) {
            if (portable) {
                PortableSupport.showStartupError(e);
            }
            throw e;
        }
    }
}
