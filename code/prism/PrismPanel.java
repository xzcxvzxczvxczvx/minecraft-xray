package prism;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;

// prism's control panel: a NORMAL desktop window (real widgets/fonts), not an
// in-game overlay. Directly mutates the live Config, so changes apply instantly
// (ore changes fire onOreChange -> rebuild filter). Alt-tab to it; settings don't
// need to sit over gameplay. Dark SaaS-style palette (matches snip).
public class PrismPanel {
    private static final Color BG = new Color(0x0e0e16), CARD = new Color(0x1a1a27),
            FG = new Color(0xe6e6f0), MUTED = new Color(0x9aa0b4), ACCENT = new Color(0x7c83ff);

    private final Config cfg;
    private final Runnable onOreChange;
    private JFrame frame;

    public PrismPanel(Config cfg, Runnable onOreChange) {
        this.cfg = cfg; this.onOreChange = onOreChange;
        SwingUtilities.invokeLater(this::build);
    }

    public void toggle()  { if (frame != null) SwingUtilities.invokeLater(() -> { frame.setVisible(!frame.isVisible()); if (frame.isVisible()) frame.toFront(); }); }
    public void dispose() { if (frame != null) SwingUtilities.invokeLater(frame::dispose); }

    private void build() {
        try { UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName()); } catch (Exception ignore) {}
        frame = new JFrame("prism");
        frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        frame.setSize(330, 430);
        frame.setLocation(60, 60);
        frame.setAlwaysOnTop(true);

        JPanel root = new JPanel();
        root.setBackground(BG);
        root.setBorder(new EmptyBorder(16, 18, 16, 18));
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));

        JLabel title = new JLabel("prism ESP");
        title.setFont(new Font("Segoe UI", Font.BOLD, 20));
        title.setForeground(FG);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        root.add(title);
        root.add(Box.createVerticalStrut(14));

        root.add(toggle("Boxes", cfg.boxes, b -> cfg.boxes = b));
        root.add(toggle("Minimap", cfg.minimap, b -> cfg.minimap = b));
        root.add(toggle("View-bob lock", cfg.bob, b -> cfg.bob = b));
        root.add(Box.createVerticalStrut(10));

        String[] ores = { "Diamond", "Valuable", "All" };
        int oreIdx = cfg.oreList.length == 1 ? 0 : (cfg.oreList.length == 0 ? 2 : 1);
        root.add(combo("Ores", ores, oreIdx, i -> {
            cfg.oreList = switch (i) {
                case 0 -> new String[]{"diamond"};
                case 2 -> new String[0];
                default -> new String[]{"diamond","emerald","gold","lapis","debris"};
            };
            if (onOreChange != null) onOreChange.run();
        }));
        root.add(Box.createVerticalStrut(6));

        root.add(slider("Range (chunks)", 1, 12, cfg.chunkRadius, v -> cfg.chunkRadius = v));
        root.add(slider("Max ores", 500, 20000, cfg.maxOres, v -> cfg.maxOres = v));
        root.add(slider("Rescan (ms)", 250, 5000, cfg.espIntervalMs, v -> cfg.espIntervalMs = v));

        frame.setContentPane(root);
        frame.setVisible(true);
    }

    // ---- styled widgets ----
    private interface BoolSet { void set(boolean b); }
    private interface IntSet { void set(int v); }

    private JComponent toggle(String name, boolean init, BoolSet set) {
        JCheckBox cb = new JCheckBox(name, init);
        cb.setFont(new Font("Segoe UI", Font.PLAIN, 14));
        cb.setForeground(FG);
        cb.setBackground(BG);
        cb.setFocusPainted(false);
        cb.setAlignmentX(Component.LEFT_ALIGNMENT);
        cb.addActionListener(e -> set.set(cb.isSelected()));
        return cb;
    }

    private JComponent combo(String name, String[] items, int sel, IntSet set) {
        JPanel p = row(name);
        JComboBox<String> box = new JComboBox<>(items);
        box.setSelectedIndex(sel);
        box.setBackground(CARD); box.setForeground(FG);
        box.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        box.setMaximumSize(new Dimension(120, 26));
        box.addActionListener(e -> set.set(box.getSelectedIndex()));
        p.add(box);
        return p;
    }

    private JComponent slider(String name, int min, int max, int init, IntSet set) {
        JPanel p = new JPanel();
        p.setBackground(BG);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setBorder(new EmptyBorder(8, 0, 0, 0));
        JLabel l = new JLabel(name + ": " + init);
        l.setForeground(MUTED); l.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        JSlider s = new JSlider(min, max, init);
        s.setBackground(BG); s.setForeground(ACCENT);
        s.setAlignmentX(Component.LEFT_ALIGNMENT);
        s.addChangeListener(e -> { int v = s.getValue(); l.setText(name + ": " + v); set.set(v); });
        p.add(l); p.add(s);
        return p;
    }

    private JPanel row(String name) {
        JPanel p = new JPanel();
        p.setBackground(BG);
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setBorder(new EmptyBorder(6, 0, 0, 0));
        JLabel l = new JLabel(name + "  ");
        l.setForeground(FG); l.setFont(new Font("Segoe UI", Font.PLAIN, 14));
        p.add(l); p.add(Box.createHorizontalGlue());
        return p;
    }
}
