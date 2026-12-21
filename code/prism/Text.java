package prism;

import java.util.HashMap;
import java.util.Map;

// Shared 3x5 pixel font for prism's in-frame UI (menu + console). Each lit pixel
// is drawn as a short horizontal GL line, so it rides the existing line pipeline
// (works in fullscreen, no font texture). Verts are [a,b,r,g,bl,alpha].
public final class Text {
    private Text() {}

    /** Draw string s at NDC (x,y) = top-left; pixel size px; aspX (=m00/m11) keeps
     *  it unstretched. Each font pixel is filled solid with horizontal scanlines. */
    public static int draw(float[] buf, int v, String s, float x, float y, float px, float aspX,
                           float r, float g, float b) {
        float cw = px * aspX, advance = cw * 4f, cx = x;
        for (int ci = 0; ci < s.length(); ci++) {
            String gl = GLYPH.get(Character.toUpperCase(s.charAt(ci)));
            if (gl != null) {
                for (int row = 0; row < 5; row++)
                    for (int col = 0; col < 3; col++)
                        if (gl.charAt(row * 3 + col) == '#') {
                            float gx = cx + col * cw, gyTop = y - row * px;
                            v = fill(buf, v, gx, gyTop - px, gx + cw, gyTop, r, g, b, 1f);
                        }
            }
            cx += advance;
        }
        return v;
    }

    /** Fill an NDC rect with horizontal scanlines (our pipeline only draws lines). */
    public static int fill(float[] buf, int v, float x0, float y0, float x1, float y1,
                           float r, float g, float b, float a) {
        int n = Math.max(2, (int) (Math.abs(y1 - y0) / 0.0035f));
        for (int i = 0; i <= n; i++) {
            float yy = y0 + (y1 - y0) * i / n;
            buf[v++] = x0; buf[v++] = yy; buf[v++] = r; buf[v++] = g; buf[v++] = b; buf[v++] = a;
            buf[v++] = x1; buf[v++] = yy; buf[v++] = r; buf[v++] = g; buf[v++] = b; buf[v++] = a;
        }
        return v;
    }

    /** Rough vertex budget for a string (upper bound). */
    public static int budget(String s) { return s.length() * 15 * 14 * 6; }

    private static final Map<Character, String> GLYPH = new HashMap<>();
    private static void put(String c, String r0, String r1, String r2, String r3, String r4) {
        GLYPH.put(c.charAt(0), r0 + r1 + r2 + r3 + r4);
    }
    static {
        put("A", ".#.","#.#","###","#.#","#.#");
        put("B", "##.","#.#","##.","#.#","##.");
        put("C", ".##","#..","#..","#..",".##");
        put("D", "##.","#.#","#.#","#.#","##.");
        put("E", "###","#..","##.","#..","###");
        put("F", "###","#..","##.","#..","#..");
        put("G", ".##","#..","#.#","#.#",".##");
        put("H", "#.#","#.#","###","#.#","#.#");
        put("I", "###",".#.",".#.",".#.","###");
        put("J", "..#","..#","..#","#.#",".#.");
        put("K", "#.#","#.#","##.","#.#","#.#");
        put("L", "#..","#..","#..","#..","###");
        put("M", "#.#","###","###","#.#","#.#");
        put("N", "#.#","###","###","###","#.#");
        put("O", ".#.","#.#","#.#","#.#",".#.");
        put("P", "##.","#.#","##.","#..","#..");
        put("Q", ".#.","#.#","#.#","###",".##");
        put("R", "##.","#.#","##.","#.#","#.#");
        put("S", ".##","#..",".#.","..#","##.");
        put("T", "###",".#.",".#.",".#.",".#.");
        put("U", "#.#","#.#","#.#","#.#","###");
        put("V", "#.#","#.#","#.#","#.#",".#.");
        put("W", "#.#","#.#","###","###","#.#");
        put("X", "#.#","#.#",".#.","#.#","#.#");
        put("Y", "#.#","#.#",".#.",".#.",".#.");
        put("Z", "###","..#",".#.","#..","###");
        put("0", "###","#.#","#.#","#.#","###");
        put("1", ".#.","##.",".#.",".#.","###");
        put("2", "##.","..#",".#.","#..","###");
        put("3", "##.","..#",".#.","..#","##.");
        put("4", "#.#","#.#","###","..#","..#");
        put("5", "###","#..","##.","..#","##.");
        put("6", ".##","#..","###","#.#","###");
        put("7", "###","..#",".#.",".#.",".#.");
        put("8", "###","#.#","###","#.#","###");
        put("9", "###","#.#","###","..#","##.");
        put(" ", "...","...","...","...","...");
        put(":", "...",".#.","...",".#.","...");
        put(".", "...","...","...","...",".#.");
        put("-", "...","...","###","...","...");
        put("_", "...","...","...","...","###");
        put(">", "#..",".#.","..#",".#.","#..");
    }
}
