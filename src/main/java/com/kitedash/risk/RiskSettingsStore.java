package com.kitedash.risk;

import com.kitedash.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/** Remembers today's limits across restarts. Plain properties file: no extra dependencies. */
@Component
public class RiskSettingsStore {
    private static final Logger log = LoggerFactory.getLogger(RiskSettingsStore.class);

    /**
     * mockBook is true only for a file written while this app still had a mock account (key "dryRunBook=true").
     * Its selection and armed flags describe mock positions, so they must not be applied to the real account.
     * This app now always writes false; the mock account lives in the separate Kite Dash Mock Trading app.
     */
    public record Saved(double maxLoss, boolean armed, LocalDate date, boolean includeCharges,
                        double selMaxLoss, boolean selArmed, Set<String> selection, boolean mockBook, double selTarget, double target) {}

    private final Path file;

    public RiskSettingsStore(AppProperties props) {
        this.file = Path.of(props.dataDir()).resolve("risk.properties");
    }

    public Optional<Saved> load() {
        if (!Files.exists(file)) return Optional.empty();
        try (InputStream in = Files.newInputStream(file)) {
            Properties p = new Properties();
            p.load(in);
            String sel = p.getProperty("selection", "");
            Set<String> selection = new LinkedHashSet<>();
            Arrays.stream(sel.split("\n")).map(String::trim).filter(s -> !s.isEmpty()).forEach(selection::add);
            return Optional.of(new Saved(
                    Double.parseDouble(p.getProperty("maxLoss", "0")),
                    Boolean.parseBoolean(p.getProperty("armed", "false")),
                    LocalDate.parse(p.getProperty("date")),
                    Boolean.parseBoolean(p.getProperty("includeCharges", "false")),
                    Double.parseDouble(p.getProperty("selMaxLoss", "0")),
                    Boolean.parseBoolean(p.getProperty("selArmed", "false")),
                    Set.copyOf(selection),
                    Boolean.parseBoolean(p.getProperty("dryRunBook", "false")),
                    Double.parseDouble(p.getProperty("selTarget", "0")),
                    Double.parseDouble(p.getProperty("target", "0"))));
        } catch (IOException | RuntimeException e) {
            log.warn("Ignoring unreadable {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    public void save(Saved s) {
        try {
            Files.createDirectories(file.getParent());
            Properties p = new Properties();
            p.setProperty("maxLoss", Double.toString(s.maxLoss()));
            p.setProperty("armed", Boolean.toString(s.armed()));
            p.setProperty("date", s.date().toString());
            p.setProperty("includeCharges", Boolean.toString(s.includeCharges()));
            p.setProperty("selMaxLoss", Double.toString(s.selMaxLoss()));
            p.setProperty("selArmed", Boolean.toString(s.selArmed()));
            p.setProperty("selection", String.join("\n", s.selection()));
            p.setProperty("dryRunBook", Boolean.toString(s.mockBook()));
            p.setProperty("selTarget", Double.toString(s.selTarget()));
            p.setProperty("target", Double.toString(s.target()));
            try (OutputStream out = Files.newOutputStream(file)) {
                p.store(out, "kitedash risk settings");
            }
        } catch (IOException e) {
            log.warn("Could not save {}: {}", file, e.getMessage());
        }
    }
}
