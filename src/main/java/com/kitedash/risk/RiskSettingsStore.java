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
     * dryRunBook records whether the limits were armed against the mock account (true) or the real one.
     * A restart always comes back in dry run, so a limit armed against the real account is not re-armed against the mock one.
     */
    public record Saved(double maxLoss, boolean armed, LocalDate date, boolean includeCharges,
                        double selMaxLoss, boolean selArmed, Set<String> selection, boolean dryRunBook) {}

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
                    // files written before dry run had its own account were always about the real account
                    Boolean.parseBoolean(p.getProperty("dryRunBook", "false"))));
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
            p.setProperty("dryRunBook", Boolean.toString(s.dryRunBook()));
            try (OutputStream out = Files.newOutputStream(file)) {
                p.store(out, "kitedash risk settings");
            }
        } catch (IOException e) {
            log.warn("Could not save {}: {}", file, e.getMessage());
        }
    }
}
