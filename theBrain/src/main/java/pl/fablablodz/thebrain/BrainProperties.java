package pl.fablablodz.thebrain;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Everything configurable, from application.properties (prefix "thebrain.").
 * Wrong or missing grid/pickup settings stop the application at startup
 * with a clear message.
 */
@ConfigurationProperties(prefix = "thebrain")
public record BrainProperties(
        @DefaultValue Serial serial,
        Grid grid,
        List<Pickup> pickups,
        @DefaultValue("state/grid.txt") String stateFile,
        @DefaultValue("5") int maxQueued,
        @DefaultValue("3000") double carryFeedMmMin,
        @DefaultValue("true") boolean webUi) {

    /** USB serial link to the Mega. */
    public record Serial(
            @DefaultValue("/dev/plotter") String port,
            @DefaultValue("115200") int baud,
            @DefaultValue("6") int readyTimeoutSec,
            @DefaultValue("60") int lineTimeoutSec,
            @DefaultValue("120") int homeTimeoutSec,
            @DefaultValue("false") boolean simulate) {
    }

    /**
     * The board. Cell (col 0, row 0) has its CENTRE at (originXMm, originYMm) in
     * machine coordinates (after homing). col grows with +X, row grows with +Y.
     */
    public record Grid(int columns, int rows, double cellXSizeMm, double cellYSizeMm, double originXMm, double originYMm) {

        public Grid {
            if (columns < 1 || rows < 1 || cellXSizeMm <= 0 || cellYSizeMm <= 0) {
                throw new IllegalArgumentException(
                        "thebrain.grid: columns, rows and cell-size-mm must be positive");
            }
        }

        public double cellX(int col) {
            return originXMm + col * cellXSizeMm;
        }

        public double cellY(int row) {
            return originYMm + row * cellYSizeMm;
        }

        /** Is the machine point inside the board's rectangle? */
        public boolean contains(double x, double y) {
        	double halfX = cellXSizeMm / 2;
        	double halfY = cellYSizeMm / 2;
            return x >= originXMm - halfX && x <= cellX(columns - 1) + halfX
                    && y >= originYMm - halfY && y <= cellY(rows - 1) + halfY;
        }
    }

    /** A place where the head picks up discs of one colour (machine coordinates, mm). */
    public record Pickup(String name, String color, double x, double y) {

        public Pickup {
            if (name == null || name.isBlank() || color == null || color.isBlank()) {
                throw new IllegalArgumentException("thebrain.pickups: every pickup needs a name and a color");
            }
            name = name.trim();
            color = color.trim().toLowerCase(Locale.ROOT);
        }
    }

    public BrainProperties {
        if (grid == null) {
            throw new IllegalArgumentException("thebrain.grid.* is missing in the configuration");
        }
        if (pickups == null || pickups.isEmpty()) {
            throw new IllegalArgumentException("thebrain.pickups[0].* is missing in the configuration");
        }
        pickups = List.copyOf(pickups);
        Set<String> names = new HashSet<>();
        Set<String> colors = new HashSet<>();
        for (Pickup p : pickups) {
            if (!names.add(p.name())) {
                throw new IllegalArgumentException("Duplicate pickup name: " + p.name());
            }
            if (!colors.add(p.color())) {
                throw new IllegalArgumentException("Two pickups have the same color: " + p.color());
            }
            if (grid.contains(p.x(), p.y())) {
                throw new IllegalArgumentException("Pickup " + p.name() + " lies inside the grid");
            }
        }
    }

    public Optional<Pickup> pickupForColor(String color) {
        String c = color.trim().toLowerCase(Locale.ROOT);
        return pickups.stream().filter(p -> p.color().equals(c)).findFirst();
    }

    public List<String> colors() {
        return pickups.stream().map(Pickup::color).toList();
    }
}
