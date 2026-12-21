package prism;

import java.util.HashMap;
import java.util.Map;

// Parses Mojang's official ProGuard mapping (client.txt) for a given MC version
// and translates stable deobfuscated names -> the obfuscated runtime names that
// reflection actually needs. Mojang ships this for every version 1.14.4+, so one
// parser covers ALL modern vanilla versions -- profiles keep readable names and
// stay version-independent. (1.8.9/1.7.10 predate official maps -> legacy MCP
// source, handled separately later.)
//
// Format (per line):
//   <deobf.Class.Name> -> <obf>:
//       <type> <deobfField> -> <obfField>
//       <lineinfo>:<ret> <deobfMethod>(<args>) -> <obfMethod>
public class MojangMappings {
    // deobf class name (dotted) -> obf class name (dotted)
    private final Map<String, String> classObf = new HashMap<>();
    // deobf class -> (deobf field -> obf field)
    private final Map<String, Map<String, String>> fieldObf = new HashMap<>();
    // deobf class -> (deobf method name -> obf method name); overloads: first wins
    private final Map<String, Map<String, String>> methodObf = new HashMap<>();
    // deobf class -> (deobf method name -> ALL obf names); overloads each get a DISTINCT
    // obf name under proguard, so first-wins above can pick the wrong signature. Callers
    // that know the param signature try every candidate against it (the robust path).
    private final Map<String, Map<String, java.util.List<String>>> methodObfAll = new HashMap<>();

    public static MojangMappings parse(String text) {
        MojangMappings m = new MojangMappings();
        String curDeobf = null;
        for (String raw : text.split("\n")) {
            String line = raw.replace("\r", "");
            if (line.isEmpty() || line.startsWith("#")) continue;
            boolean indented = line.startsWith("    ") || line.startsWith("\t");
            String s = line.trim();
            int arrow = s.indexOf(" -> ");
            if (arrow < 0) continue;
            String left = s.substring(0, arrow);
            String right = s.substring(arrow + 4);

            if (!indented && right.endsWith(":")) {            // class line
                curDeobf = left.trim();
                m.classObf.put(curDeobf, right.substring(0, right.length() - 1).trim());
            } else if (indented && curDeobf != null) {         // member line
                int paren = left.indexOf('(');
                if (paren >= 0) {                               // method: "[ln:ln:]<ret> name(args)"
                    String head = left.substring(0, paren);
                    int sp = head.lastIndexOf(' ');
                    if (sp < 0) continue;
                    String mname = head.substring(sp + 1).trim();
                    m.methodObf.computeIfAbsent(curDeobf, k -> new HashMap<>()).putIfAbsent(mname, right.trim());
                    m.methodObfAll.computeIfAbsent(curDeobf, k -> new HashMap<>())
                                  .computeIfAbsent(mname, k -> new java.util.ArrayList<>()).add(right.trim());
                } else {                                        // field: "<type> <deobfField>"
                    int sp = left.lastIndexOf(' ');
                    if (sp < 0) continue;
                    String fname = left.substring(sp + 1).trim();
                    m.fieldObf.computeIfAbsent(curDeobf, k -> new HashMap<>()).put(fname, right.trim());
                }
            }
        }
        return m;
    }

    /** obfuscated runtime class name for a deobfuscated class, or the input if unmapped. */
    public String obfClass(String deobf) {
        return classObf.getOrDefault(deobf, deobf);
    }

    /** obfuscated runtime field name for deobfClass.deobfField, or the field if unmapped. */
    public String obfField(String deobfClass, String deobfField) {
        Map<String, String> fs = fieldObf.get(deobfClass);
        return (fs != null && fs.containsKey(deobfField)) ? fs.get(deobfField) : deobfField;
    }

    /** obfuscated runtime method name for deobfClass.deobfMethod, or the method if unmapped. */
    public String obfMethod(String deobfClass, String deobfMethod) {
        Map<String, String> ms = methodObf.get(deobfClass);
        return (ms != null && ms.containsKey(deobfMethod)) ? ms.get(deobfMethod) : deobfMethod;
    }

    /** ALL obf names for an overloaded deobf method (distinct under proguard), in mapping order.
     *  Empty list -> falls back to the single first-wins name so callers always have a candidate. */
    public java.util.List<String> obfMethods(String deobfClass, String deobfMethod) {
        Map<String, java.util.List<String>> ms = methodObfAll.get(deobfClass);
        java.util.List<String> all = ms == null ? null : ms.get(deobfMethod);
        if (all != null && !all.isEmpty()) return all;
        return java.util.Collections.singletonList(obfMethod(deobfClass, deobfMethod));
    }

    public static MojangMappings parseFile(String path) throws java.io.IOException {
        return parse(new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(path)),
                                java.nio.charset.StandardCharsets.UTF_8));
    }

    public int classCount() { return classObf.size(); }
}
