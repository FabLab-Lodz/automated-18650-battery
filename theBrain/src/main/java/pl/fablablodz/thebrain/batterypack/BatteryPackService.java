package pl.fablablodz.thebrain.batterypack;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class BatteryPackService {

	// Configurable defaults via application.yml (fallback values provided)
	@Value("${battery.grid.pitch-mm:90.0}")
	private double defaultGridHightMm;

	@Value("${battery.grid.pitch-mm:20.0}")
	private double defaultGridWidthMm;

	@Value("${battery.cell.max-ir-mohm:60.0}")
	private double defaultMaxIrMohm;

	@Value("${battery.render.pixels-per-mm:12.0}")
	private double defaultPixelsPerMm;

	// Immutable per-request configuration (100% thread-safe)
	public record GridConfig(double cellDiameterMm, double gridHightMm, double gridWidthMm, double maxAllowedIrMohm, double pixelsPerMm,
			int marginPx) {
		public static GridConfig of(Double hightOverride, Double widthOverride, Double maxIrOverride, double defaultHight,
				double defaultWidth, double defaultMaxIr, double defaultPpm) {
			return new GridConfig(18.0, hightOverride != null ? hightOverride : defaultHight,
					widthOverride != null ? widthOverride : defaultWidth,
					maxIrOverride != null ? maxIrOverride : defaultMaxIr, defaultPpm, 80);
		}
	}

	public record Cell(int id, int capacityMah, double internalResistanceMohm) {
		public double healthScore() {
			return capacityMah - (internalResistanceMohm * 10.0);
		}
	}

	public static class SeriesGroup {
		private final int groupIndex;
		private final List<Cell> cells = new ArrayList<>();

		public SeriesGroup(int groupIndex) {
			this.groupIndex = groupIndex;
		}

		public int getGroupIndex() {
			return groupIndex;
		}

		public List<Cell> getCells() {
			return Collections.unmodifiableList(cells);
		}

		public void addCell(Cell cell) {
			cells.add(cell);
		}

		public int getTotalCapacityMah() {
			return cells.stream().mapToInt(Cell::capacityMah).sum();
		}

		public double getEquivalentResistanceMohm() {
			double conductance = cells.stream().mapToDouble(c -> 1.0 / c.internalResistanceMohm()).sum();
			return 1.0 / conductance;
		}
	}

	public record PackResult(String configuration, double widthMm, double lengthMm, int effectiveCapacityMah,
			int totalInputCells, int validHealthyCells, int unusedHealthyCells, List<SeriesGroup> groups,
			byte[] pngBytes) {
	}

	public GridConfig resolveConfig(Double hightOverride, Double widthOverride, Double maxIrOverride) {
		return GridConfig.of(hightOverride, widthOverride, maxIrOverride, defaultGridHightMm, defaultGridWidthMm, defaultMaxIrMohm, defaultPixelsPerMm);
	}

	public PackResult generatePack(List<Cell> inventory, int s, int p, GridConfig config) throws IOException {
		int requiredCells = s * p;

		// 1. Filter out cells exceeding max IR and sort by health score descending
		List<Cell> healthyCells = inventory.stream()
				.filter(c -> c.internalResistanceMohm() <= config.maxAllowedIrMohm())
				.sorted(Comparator.comparingDouble(Cell::healthScore).reversed()).collect(Collectors.toList());

		if (healthyCells.size() < requiredCells) {
			throw new IllegalArgumentException(
					String.format("Insufficient healthy cells: need %d for %dS%dP, but only %d passed IR <= %.1f mΩ.",
							requiredCells, s, p, healthyCells.size(), config.maxAllowedIrMohm()));
		}

		// 2. Select the best subset of size (S * P) when surplus cells are provided
		List<Cell> optimalSubset = selectBestCellSubset(healthyCells, requiredCells);

		// 3. Distribute into S series groups using Snake Draft
		List<SeriesGroup> groups = new ArrayList<>(s);
		for (int i = 0; i < s; i++) {
			groups.add(new SeriesGroup(i));
		}

		for (int i = 0; i < optimalSubset.size(); i++) {
			int round = i / s;
			int idx = i % s;
			int targetGroup = (round % 2 == 0) ? idx : (s - 1 - idx);
			groups.get(targetGroup).addCell(optimalSubset.get(i));
		}

		// 4. Render PNG in-memory
		byte[] pngBytes = renderLayoutToPngBytes(groups, config);

		int minGroupCapacity = groups.stream().mapToInt(SeriesGroup::getTotalCapacityMah).min().orElse(0);

		return new PackResult(s + "S" + p + "P", p * config.gridWidthMm(), s * config.gridHightMm(), minGroupCapacity,
				inventory.size(), healthyCells.size(), healthyCells.size() - requiredCells, groups, pngBytes);
	}

	/**
	 * When more healthy cells are available than needed (N > required), evaluates
	 * contiguous windows in the sorted health ranking to maximize average capacity
	 * while penalizing wide capacity/IR spread.
	 */
	private List<Cell> selectBestCellSubset(List<Cell> sortedHealthyCells, int required) {
		if (sortedHealthyCells.size() == required) {
			return sortedHealthyCells;
		}

		int bestStart = 0;
		double bestWindowScore = Double.NEGATIVE_INFINITY;

		for (int start = 0; start <= sortedHealthyCells.size() - required; start++) {
			List<Cell> window = sortedHealthyCells.subList(start, start + required);

			double avgHealth = window.stream().mapToDouble(Cell::healthScore).average().orElse(0);
			int maxCap = window.stream().mapToInt(Cell::capacityMah).max().orElse(0);
			int minCap = window.stream().mapToInt(Cell::capacityMah).min().orElse(0);
			double spreadPenalty = (maxCap - minCap) * 0.5;

			double windowScore = avgHealth - spreadPenalty;
			if (windowScore > bestWindowScore) {
				bestWindowScore = windowScore;
				bestStart = start;
			}
		}
		return new ArrayList<>(sortedHealthyCells.subList(bestStart, bestStart + required));
	}

	private byte[] renderLayoutToPngBytes(List<SeriesGroup> groups, GridConfig cfg) throws IOException {
		int s = groups.size();
		int p = groups.get(0).getCells().size();

		double packWidthMm = p * cfg.gridWidthMm();
		double packHeightMm = s * cfg.gridHightMm();

		int imgWidth = (int) Math.round(packWidthMm * cfg.pixelsPerMm()) + (cfg.marginPx() * 2) + 230;
		int imgHeight = (int) Math.round(packHeightMm * cfg.pixelsPerMm()) + (cfg.marginPx() * 2);

		BufferedImage image = new BufferedImage(imgWidth, imgHeight, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = image.createGraphics();

		try {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

			g.setColor(new Color(248, 250, 252));
			g.fillRect(0, 0, imgWidth, imgHeight);

			g.setColor(new Color(15, 23, 42));
			g.setFont(new Font("SansSerif", Font.BOLD, 19));
			g.drawString(String.format("18650 Pack Layout (%dS%dP) | Rectangle Pitch: %.1f mm x %.1f mm",
					s, p, cfg.gridHightMm(), cfg.gridWidthMm()),
					cfg.marginPx(), 45);
			
			
			int cellRadiusPx = (int) Math.round((cfg.cellDiameterMm() / 2.0) * cfg.pixelsPerMm());
			int pitchPx = (int) Math.round(cfg.gridWidthMm() * cfg.pixelsPerMm());
			int pitchPy = (int) Math.round(cfg.gridHightMm() * cfg.pixelsPerMm());
			int pitchPxMargin = (int) Math.round(cfg.gridWidthMm() * cfg.pixelsPerMm() * 0.7);
			int pitchPyMargin = (int) Math.round(cfg.gridHightMm() * cfg.pixelsPerMm() * 0.9);
			
			

			for (int row = 0; row < s; row++) {
				SeriesGroup group = groups.get(row);
				boolean flipped = (row % 2 != 0);
				int centerY = cfg.marginPx() + (row * pitchPy) + (pitchPy / 2);

				// Parallel group busbar highlight
				g.setColor(flipped ? new Color(219, 234, 254) : new Color(254, 226, 226));
				g.fillRoundRect(cfg.marginPx() + 5, centerY - (pitchPy / 2) + 4, (p * pitchPx) - 10, pitchPx - 8, 16,
						16);

				for (int col = 0; col < p; col++) {
					Cell cell = group.getCells().get(col);
					int centerX = cfg.marginPx() + (col * pitchPx) + (pitchPx / 2);

					g.setColor(new Color(203, 213, 225));
					g.drawRect(cfg.marginPx() + (col * pitchPx), cfg.marginPx() + (row * pitchPx), pitchPx, pitchPx);

					g.setColor(flipped ? new Color(37, 99, 235) : new Color(220, 38, 38));
					//g.fillOval(centerX - cellRadiusPx, centerY - cellRadiusPx, cellRadiusPx * 2, cellRadiusPx * 2);
					g.fillRect(centerX - pitchPxMargin/2,
							centerY - pitchPyMargin/2,
							(int) pitchPxMargin,
							(int) pitchPyMargin);

					g.setColor(Color.WHITE);
					g.setFont(new Font("SansSerif", Font.BOLD, 13));
					drawCenteredString(g, String.format("#%d (%s)", cell.id(), flipped ? "-" : "+"), centerX,
							centerY - 12);

					g.setFont(new Font("SansSerif", Font.PLAIN, 11));
					drawCenteredString(g, cell.capacityMah() + "mAh", centerX, centerY + 4);
					drawCenteredString(g, String.format("%.1fmΩ", cell.internalResistanceMohm()), centerX,
							centerY + 18);
				}

				int statsX = cfg.marginPx() + (p * pitchPx) + 20;
				g.setColor(new Color(30, 41, 59));
				g.setFont(new Font("SansSerif", Font.BOLD, 13));
				g.drawString(String.format("S%d [%s]", row + 1, flipped ? "NEG UP" : "POS UP"), statsX, centerY - 6);

				g.setFont(new Font("SansSerif", Font.PLAIN, 12));
				g.drawString(String.format("%d mAh | Req: %.2f mΩ", group.getTotalCapacityMah(),
						group.getEquivalentResistanceMohm()), statsX, centerY + 12);
			}
			g.setColor(new Color(71, 85, 105));
			g.setFont(new Font("SansSerif", Font.BOLD, 14));
			g.drawString(String.format("Footprint: %.1f mm (W) x %.1f mm (L)", packWidthMm, packHeightMm),
					cfg.marginPx(), imgHeight - 25);
		} finally {
			g.dispose();
		}
		try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
			ImageIO.write(image, "png", baos);
			return baos.toByteArray();
		}
	}

	private void drawCenteredString(Graphics2D g, String text, int centerX, int y) {
		FontMetrics fm = g.getFontMetrics();
		g.drawString(text, centerX - (fm.stringWidth(text) / 2), y);
	}
}
