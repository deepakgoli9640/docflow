import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Reads the JaCoCo XML reports written by scripts/record-click.sh and prints, per service, every source file,
 * method and line that ran. Plain Java (run as: java ClickSummary.java <service>=<report.xml> ...).
 */
public class ClickSummary {

    /** Code that runs on its own timer, not because of the click. */
    static final String BACKGROUND = ".*(OutboxRelay|Jobs|Scheduler|Housekeeping|Recovery).*";

    public static void main(String[] args) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        int totalLines = 0;
        for (String arg : args) {
            String service = arg.substring(0, arg.indexOf('='));
            File xml = new File(arg.substring(arg.indexOf('=') + 1));
            Document doc = factory.newDocumentBuilder().parse(xml);
            Map<String, TreeSet<Integer>> lines = new TreeMap<>();
            Map<String, List<String>> methods = new LinkedHashMap<>();
            NodeList packages = doc.getElementsByTagName("package");
            for (int p = 0; p < packages.getLength(); p++) {
                Element pkg = (Element) packages.item(p);
                String pkgName = pkg.getAttribute("name");
                for (Element cls : children(pkg, "class")) {
                    String file = pkgName + "/" + cls.getAttribute("sourcefilename");
                    for (Element m : children(cls, "method")) {
                        String name = m.getAttribute("name");
                        if (covered(m) && !name.startsWith("lambda$") && !name.equals("<clinit>")) {
                            String label = name.equals("<init>") ? "constructor" : name;
                            List<String> list = methods.computeIfAbsent(file, k -> new ArrayList<>());
                            if (!list.contains(label)) {
                                list.add(label);
                            }
                        }
                    }
                }
                for (Element src : children(pkg, "sourcefile")) {
                    String file = pkgName + "/" + src.getAttribute("name");
                    for (Element line : children(src, "line")) {
                        if (Integer.parseInt(line.getAttribute("ci")) > 0) {
                            lines.computeIfAbsent(file, k -> new TreeSet<>()).add(Integer.parseInt(line.getAttribute("nr")));
                        }
                    }
                }
            }
            int serviceLines = lines.values().stream().mapToInt(TreeSet::size).sum();
            totalLines += serviceLines;
            System.out.printf("%n== %s: %d lines in %d files ==%n", service, serviceLines, lines.size());
            if (lines.isEmpty()) {
                System.out.println("   (no HPG code ran)");
            }
            for (var entry : lines.entrySet()) {
                String file = entry.getKey().replaceFirst("^com/hpg/", "");
                String tag = entry.getKey().matches(BACKGROUND) ? "   [background job, not your click]" : "";
                System.out.printf("   %-62s lines %s%s%n", file, ranges(entry.getValue()), tag);
                List<String> m = methods.get(entry.getKey());
                if (m != null && !m.isEmpty()) {
                    System.out.printf("      methods: %s%n", String.join(", ", m));
                }
            }
        }
        System.out.printf("%nTotal: %d lines of HPG code ran.%n", totalLines);
    }

    static boolean covered(Element method) {
        for (Element counter : children(method, "counter")) {
            if ("INSTRUCTION".equals(counter.getAttribute("type"))) {
                return Integer.parseInt(counter.getAttribute("covered")) > 0;
            }
        }
        return false;
    }

    static List<Element> children(Element parent, String tag) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element e && e.getTagName().equals(tag)) {
                out.add(e);
            }
        }
        return out;
    }

    /** 3,4,5,9 -> "3-5, 9". */
    static String ranges(TreeSet<Integer> numbers) {
        StringBuilder sb = new StringBuilder();
        Integer start = null, prev = null;
        for (int n : numbers) {
            if (start == null) {
                start = prev = n;
            } else if (n == prev + 1) {
                prev = n;
            } else {
                append(sb, start, prev);
                start = prev = n;
            }
        }
        if (start != null) {
            append(sb, start, prev);
        }
        return sb.toString();
    }

    static void append(StringBuilder sb, int start, int end) {
        if (sb.length() > 0) {
            sb.append(", ");
        }
        sb.append(start == end ? String.valueOf(start) : start + "-" + end);
    }
}
