/*
  MC 时长 · 一次性静态分析刷新（Java 版）
  ---------------------------------------
  作用：扫存档统计 + 会话日志 → 更新 PCL 主页卡片 + 面板页 + 会话索引，然后退出。
  没有常驻进程、不开端口、不联网。

  用法：  javaw -jar refresh.jar        （静默，主页【更新统计】按钮走的就是这个）
          java  -jar refresh.jar        （有控制台，能看日志）
  编译：  javac -encoding UTF-8 --release 11 -d . Refresh.java
          jar --create --file refresh.jar --main-class Refresh Refresh.class
*/

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import java.util.zip.GZIPInputStream;

public class Refresh {

    static final Charset UTF8 = StandardCharsets.UTF_8;
    static final long DAY = 86400L;
    static final long MC_DAY = 1200L;   // 1 游戏日 = 20 分钟现实时间
    static final String[] STAT_KEYS = {
            "minecraft:play_time", "play_one_minute", "minecraft:total_world_time"
    };
    static final String X0 = "<!-- ===== 统计卡片 开始（自动生成，改这里会被覆盖） ===== -->";
    static final String X1 = "<!-- ===== 统计卡片 结束 ===== -->";

    static Path DIR, DATA, HOME, INDEX, PANEL, TPL, XAML_TPL;
    static final List<Path> CLI_PCL_DIRS = new ArrayList<>();   // --pcl（可重复多次）
    static final List<Path> CLI_MC_DIRS = new ArrayList<>();    // --mc （可重复多次）
    static final List<Path> PCL_DIRS = new ArrayList<>();       // 接入的所有 PCL 数据目录
    static List<Path> PCL_CUSTOMS = new ArrayList<>();          // 要写入的 Custom.xaml（每个 PCL 一份）
    static final List<Path> ROOTS = new ArrayList<>();          // 所有游戏根目录（.minecraft）
    static final Map<String, String> ROOT_ALIAS = new LinkedHashMap<>();  // 根目录 key -> 短名
    static final Set<String> DUP_INST = new HashSet<>();        // 跨目录重名的实例名
    static PrintStream out;

    // ================= 入口 =================
    public static void main(String[] args) {
        // 控制台用系统原生编码输出，避免中文乱码；静默运行时无所谓
        try {
            String enc = System.getProperty("native.encoding", "GBK");
            out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, enc);
        } catch (Exception e) {
            out = System.out;
        }
        long t0 = System.currentTimeMillis();
        try {
            DIR = Paths.get(System.getProperty("user.dir"));
            // 若从别处启动，以 jar / class 所在目录为准
            try {
                Path jar = Paths.get(Refresh.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                Path d = Files.isDirectory(jar) ? jar : jar.getParent();
                if (d != null && Files.exists(d.resolve("panel.tpl.html"))) DIR = d;
            } catch (Exception ignore) { }

            // 数据目录：默认跟程序放一起；config.ini 里写了 data= 就改到那里去。
            // 模板和 jar 永远在程序目录，只有「生成物」跟着数据目录走。
            DATA = DIR;
            String cfgData = configValue("data");
            if (cfgData != null) {
                try {
                    Path d = Paths.get(cfgData);
                    Files.createDirectories(d);
                    DATA = d;
                } catch (Exception e) {
                    log("⚠ 配置里的数据目录用不了（" + cfgData + "），这次仍写程序目录");
                    DATA = DIR;
                }
            }

            HOME = DATA.resolve("PCL主页.xaml");
            INDEX = DATA.resolve("sessions.json");
            PANEL = DATA.resolve("panel.html");
            TPL = DIR.resolve("panel.tpl.html");
            XAML_TPL = DIR.resolve("PCL主页.tpl.xaml");
            if (!DATA.equals(DIR)) log("数据目录：" + DATA + "（config.ini 里指定，统计产物都写这儿）");

            // 刚克隆下来时只有模板，没有 PCL主页.xaml —— 从模板生成一份
            try {
                if (!Files.exists(HOME) && Files.exists(XAML_TPL)) {
                    Files.copy(XAML_TPL, HOME);
                    log("主页：从模板 PCL主页.tpl.xaml 生成首份 PCL主页.xaml");
                }
            } catch (Exception ignore) { }

            // 可选参数：--pcl "<PCL 数据目录>"、--mc "<游戏根目录>"，两个都可以给多次
            for (int i = 0; i < args.length; i++) {
                if ("--pcl".equals(args[i]) && i + 1 < args.length) {
                    try { CLI_PCL_DIRS.add(Paths.get(args[++i])); } catch (Exception ignore) { }
                } else if ("--mc".equals(args[i]) && i + 1 < args.length) {
                    try { CLI_MC_DIRS.add(Paths.get(args[++i])); } catch (Exception ignore) { }
                }
            }

            // 找不到 PCL 也能跑：只更新面板，不碰主页（没有 PCL 的人照样能看统计）
            PCL_CUSTOMS = pclCustomPaths();
            if (PCL_CUSTOMS.isEmpty()) {
                log("· 没找到 PCL 的主页文件，本次只生成面板，不动主页");
            }

            run(t0);
        } catch (Exception e) {
            log("✗ 运行出错：" + e);
            e.printStackTrace(out);
            System.exit(1);
        }
    }

    static void log(String s) { out.println(s); }

    // ================= 定位 PCL / Minecraft 根目录 =================
    /** 所有要写入的 PCL 主页文件（Custom.xaml）；顺带把 PCL_DIRS 填好。 */
    static List<Path> pclCustomPaths() {
        List<Path> res = new ArrayList<>();

        // 0) 命令行指定（安装器或 refresh.vbs 传进来的）。校验不过就静默忽略
        for (Path p : CLI_PCL_DIRS) addPclDir(p, "命令行指定");

        // 1) 安装器写下的 config.ini：pcl= 可以写多行
        for (String s : configValues("pcl")) {
            try { addPclDir(Paths.get(s), "安装时记录"); } catch (Exception ignore) { }
        }

        // 2) 没配置才就地扫：脚本上级目录里带 Setup.ini 的都算，扫出几个接几个
        if (PCL_DIRS.isEmpty()) {
            List<Path> bases = new ArrayList<>();
            Path up = DIR.getParent();
            for (int i = 0; i < 3 && up != null; i++) { bases.add(up); up = up.getParent(); }

            List<Path> withExe = new ArrayList<>(), plain = new ArrayList<>();
            for (Path base : bases) {
                for (Path d : listDirs(base)) {
                    if (!Files.exists(d.resolve("Setup.ini"))) continue;
                    if (containsPath(withExe, d) || containsPath(plain, d)) continue;
                    boolean hasExe = false;
                    try (Stream<Path> f = Files.list(d)) {
                        hasExe = f.anyMatch(p -> p.getFileName().toString().matches("(?i)^Plain Craft Launcher.*\\.exe$"));
                    } catch (Exception ignore) { }
                    (hasExe ? withExe : plain).add(d);
                }
            }
            for (Path d : (withExe.isEmpty() ? plain : withExe)) addPclDir(d, "就近扫到");

            // 3) 常见位置
            if (PCL_DIRS.isEmpty()) {
                String home = System.getenv("USERPROFILE");
                if (home == null) home = System.getProperty("user.home");
                for (String rel : new String[]{"Desktop\\PCL", "Desktop\\PCL2", "AppData\\Roaming\\PCL"}) {
                    Path dir = Paths.get(home, rel);
                    if (Files.isDirectory(dir) && Files.exists(dir.resolve("Setup.ini"))) addPclDir(dir, "常见位置");
                }
            }
        }

        for (Path d : PCL_DIRS) res.add(d.resolve("Custom.xaml"));
        return res;
    }

    /** 校验并登记一个 PCL 目录；传的是程序目录（Setup.ini 在子目录里）也认。 */
    static void addPclDir(Path dir, String why) {
        if (dir == null) return;
        try {
            if (!Files.isDirectory(dir)) return;
            Path real = dir;
            if (!Files.exists(real.resolve("Setup.ini"))) {
                Path alt = null;
                for (Path sub : listDirs(real)) {
                    if (Files.exists(sub.resolve("Setup.ini"))) { alt = sub; break; }
                }
                if (alt == null) return;
                real = alt;
            }
            if (containsPath(PCL_DIRS, real)) return;
            log("PCL 目录：" + real + "（" + why + "）");
            PCL_DIRS.add(real);
        } catch (Exception ignore) { }
    }

    static boolean containsPath(List<Path> list, Path p) {
        String k = rootKey(p);
        for (Path e : list) if (rootKey(e).equals(k)) return true;
        return false;
    }

    /** 收集所有游戏根目录：--mc 优先，其次 config 的 game=，都没有才从 PCL 推。 */
    static List<Path> mcRoots() {
        for (Path p : CLI_MC_DIRS) addRoot(p, "命令行指定");
        for (String s : configValues("game")) {
            try { addRoot(Paths.get(s), "安装时记录"); } catch (Exception ignore) { }
        }
        // 一条都没配上（或配的都失效了）才去问 PCL
        if (ROOTS.isEmpty()) {
            for (Path pcl : PCL_DIRS) {
                String who = pcl.getFileName() == null ? "PCL" : pcl.getFileName().toString();
                Path g = gameFromPcl(pcl);
                if (g != null) addRoot(g, who + " 的启动目录");
                Path sibling = pcl.getParent() == null ? null : pcl.getParent().resolve(".minecraft");
                if (sibling != null && Files.isDirectory(sibling)) addRoot(sibling, who + " 旁边的 .minecraft");
            }
        }
        return ROOTS;
    }

    static void addRoot(Path p, String why) {
        if (p == null) return;
        try {
            if (!Files.isDirectory(p.resolve("versions"))) return;
            if (containsPath(ROOTS, p)) return;
            ROOTS.add(p);
            log("游戏目录：" + p + "（" + why + "）");
        } catch (Exception ignore) { }
    }

    /** 从某个 PCL 的 Setup.ini 读出它正在用的 .minecraft。 */
    static Path gameFromPcl(Path pcl) {
        try {
            String txt = readText(pcl.resolve("Setup.ini"));
            if (txt == null) return null;
            Matcher m = Pattern.compile("(?m)^\\s*LaunchFolderSelect\\s*[:=]\\s*\"?([^\\r\\n\"]+)\"?").matcher(txt);
            if (!m.find()) return null;
            String p = m.group(1).trim().replaceAll("\\\\+$", "");
            if (p.isEmpty()) return null;
            Path cand;
            if (p.charAt(0) == '$') {
                // PCL 的 "$.minecraft" 相对写法，相对于 PCL 数据目录的上一层
                Path base = pcl.getParent();
                if (base == null) return null;
                cand = base.resolve(p.substring(1).replaceFirst("^[\\\\/]+", ""));
            } else {
                cand = Paths.get(p);
            }
            return Files.exists(cand) ? cand : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 根目录的稳定标识：绝对路径小写。索引里靠它区分「同名实例属于哪个目录」。 */
    static String rootKey(Path p) {
        return p.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
    }

    /** 给每个游戏目录起个短名，界面上用来区分（重名自动加序号）。 */
    static void buildAliases() {
        ROOT_ALIAS.clear();
        Set<String> used = new HashSet<>();
        for (Path r : ROOTS) {
            String base = baseLabel(r);
            String label = base;
            int n = 1;
            while (used.contains(label.toLowerCase(Locale.ROOT))) label = base + "(" + (++n) + ")";
            used.add(label.toLowerCase(Locale.ROOT));
            ROOT_ALIAS.put(rootKey(r), label);
        }
    }

    static String baseLabel(Path root) {
        String name = root.getFileName() == null ? "Minecraft" : root.getFileName().toString();
        if (name.startsWith(".") && root.getParent() != null && root.getParent().getFileName() != null) {
            name = root.getParent().getFileName().toString();   // .minecraft → 上一层目录名
        }
        return name.isEmpty() ? "Minecraft" : name;
    }

    /** 实例显示名：只有一个目录就原样；多个目录且重名时前面加目录短名。 */
    static String instLabel(String rk, String name) {
        String base = name == null ? "" : name;
        if (ROOTS.size() <= 1) return base;
        if (DUP_INST.contains(base)) return ROOT_ALIAS.getOrDefault(rk, "?") + " · " + base;
        return base;
    }

    /** 汇总表的复合键 = 目录 key + '|' + 实例名。 */
    static String rootOfKey(String k) {
        int i = k.lastIndexOf('|');
        return i < 0 ? "" : k.substring(0, i);
    }

    static String instOfKey(String k) {
        int i = k.lastIndexOf('|');
        return i < 0 ? k : k.substring(i + 1);
    }

    static String keyLabel(String k) { return instLabel(rootOfKey(k), instOfKey(k)); }

    // ================= 小工具 =================
    static String pad(long n) { return (n < 10 ? "0" : "") + n; }

    static String dayKey(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toString();
    }

    static String dayKey(LocalDate d) { return d.toString(); }

    static String fmtDur(double raw) {
        long sec = Math.max(0, Math.round(raw));
        long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        if (h > 0) return h + " 小时 " + (m > 0 ? m + " 分" : "");
        if (m > 0) return m + " 分 " + (s > 0 ? s + " 秒" : "");
        return s + " 秒";
    }

    static String fmtShort(double raw) {
        long sec = Math.max(0, Math.round(raw));
        long h = sec / 3600;
        long m = Math.round((sec % 3600) / 60.0);
        if (h > 0) return h + "h" + (m > 0 ? m + "m" : "");
        return m + "m";
    }

    /** 主页紧凑列表用：中文、不含「秒」、整点省略分钟。 */
    static String fmtZip(double raw) {
        long sec = Math.max(0, Math.round(raw));
        long h = sec / 3600;
        long m = Math.round((sec % 3600) / 60.0);
        if (h > 0) return h + " 小时" + (m > 0 ? " " + m + " 分" : "");
        if (m > 0) return m + " 分";
        return sec > 0 ? "不足 1 分" : "";
    }

    /** 网格格子里用：去掉所有空格，控制宽度。 */
    static String fmtTight(double raw) {
        long sec = Math.max(0, Math.round(raw));
        long h = sec / 3600;
        long m = Math.round((sec % 3600) / 60.0);
        if (h > 0) return h + "时" + (m > 0 ? m + "分" : "");
        if (m > 0) return m + "分";
        return sec > 0 ? "<1分" : "—";
    }

    static String esc(String s) {
        return String.valueOf(s)
                .replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 内嵌 <script> 的 JSON 字符串：转义引号、反斜杠与尖括号。 */
    static String jsStr(String s) {
        return "\"" + String.valueOf(s)
                .replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
                .replace("\r", "\\r").replace("\n", "\\n") + "\"";
    }

    static List<Path> listDirs(Path base) {
        if (base == null || !Files.isDirectory(base)) return new ArrayList<>();
        try (Stream<Path> s = Files.list(base)) {
            return s.filter(Files::isDirectory)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 读 UTF-8 文本（自动吃掉 BOM）；读不了返回 null。故意不用 Files.readString，兼容 Java 8。 */
    static String readText(Path p) {
        try {
            byte[] b = Files.readAllBytes(p);
            int off = (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) ? 3 : 0;
            return new String(b, off, b.length - off, UTF8);
        } catch (Exception e) {
            return null;
        }
    }

    /** 写 UTF-8 文本（不用 Files.writeString，兼容 Java 8）。 */
    static void writeText(Path p, String s) throws IOException {
        Files.write(p, s.getBytes(UTF8));
    }

    /** 读 config.ini 里某个键的所有值（同一个键可以重复多行，用来写多个目录）。 */
    static List<String> configValues(String key) {
        List<String> res = new ArrayList<>();
        Path cfg = DIR.resolve("config.ini");
        if (!Files.isRegularFile(cfg)) return res;
        String txt = readText(cfg);
        if (txt == null) return res;
        for (String line : txt.split("\\r?\\n")) {
            if (line.trim().startsWith("#")) continue;
            int i = line.indexOf('=');
            if (i <= 0) continue;
            if (line.substring(0, i).trim().equalsIgnoreCase(key)) {
                String v = line.substring(i + 1).trim();
                if (!v.isEmpty() && !res.contains(v)) res.add(v);
            }
        }
        return res;
    }

    /** 只取第一个值（给只关心单个值的地方用）。 */
    static String configValue(String key) {
        List<String> v = configValues(key);
        return v.isEmpty() ? null : v.get(0);
    }

    // ================= 会话日志解析 =================
    // 老格式：[2811月2026 15:38:57.987]  —— 带日期、带毫秒（日期随区域设置变化，只取时间）
    // 新格式：[21:03:37]                 —— 26.x 起去掉了日期和毫秒，必须一并认
    static final Pattern TS = Pattern.compile("(?m)^\\[[^\\]\\n]{0,24}?(\\d{2}):(\\d{2}):(\\d{2})(?:[.,]\\d{1,3})?\\]");

    /** 返回 {first, last}，单位秒；没有时间戳则返回 null */
    static int[] parseTimes(String text) {
        Matcher m = TS.matcher(text);
        Integer first = null, last = null;
        while (m.find()) {
            int v = Integer.parseInt(m.group(1)) * 3600
                    + Integer.parseInt(m.group(2)) * 60
                    + Integer.parseInt(m.group(3));
            if (first == null) first = v;
            last = v;
        }
        if (first == null) return null;
        return new int[]{first, last};
    }

    static int sessionSec(Integer first, Integer last) {
        if (first == null || last == null) return 0;
        long d = (long) last - first;
        if (d < 0) d += DAY;      // 跨零点
        if (d > DAY) d = DAY;     // 异常值保护
        return (int) d;
    }

    // ================= 索引 =================
    static class Sess {
        String i, f, d;
        String r;          // 所属游戏目录的 key（rootKey）；旧索引没有这一项，加载后补上
        Integer s, e;
        int sec;
        boolean live;
    }

    static String sessKey(Sess s) {
        return (s.r == null ? "" : s.r) + "|" + s.i + "|" + s.f;
    }

    /** 主页「最近在玩」用的一行。 */
    static class Recent {
        String when = "", root = "", name = "";
        long sec;
        boolean live;
    }

    static List<Sess> loadIndex() {
        List<Sess> list = new ArrayList<>();
        String txt = readText(INDEX);
        if (txt == null) return list;
        try {
            Object root = Json.parse(txt);
            if (root instanceof Map) {
                Object arr = ((Map<?, ?>) root).get("sessions");
                if (arr instanceof List) {
                    for (Object o : (List<?>) arr) {
                        if (!(o instanceof Map)) continue;
                        Map<?, ?> m = (Map<?, ?>) o;
                        Sess s = new Sess();
                        s.i = str(m.get("i"));
                        s.f = str(m.get("f"));
                        s.d = str(m.get("d"));
                        s.r = str(m.get("r"));
                        s.s = m.get("s") == null ? null : (int) Math.round(num(m.get("s")));
                        s.e = m.get("e") == null ? null : (int) Math.round(num(m.get("e")));
                        s.sec = (int) Math.round(num(m.get("sec")));
                        s.live = num(m.get("live")) > 0;
                        if (s.i != null && s.f != null && s.d != null) list.add(s);
                    }
                }
            }
        } catch (Exception e) {
            log("⚠ 索引读取失败，按空索引处理：" + e.getMessage());
        }
        return list;
    }

    static String str(Object o) { return o == null ? null : String.valueOf(o); }

    static double num(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o == null) return 0;
        try { return Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    static void saveIndex(List<Sess> sessions) {
        StringBuilder b = new StringBuilder();
        b.append("{\"version\":2,\"sessions\":[");
        for (int k = 0; k < sessions.size(); k++) {
            Sess s = sessions.get(k);
            if (k > 0) b.append(',');
            b.append("{\"i\":").append(jstr(s.i))
                    .append(",\"f\":").append(jstr(s.f))
                    .append(",\"d\":").append(jstr(s.d))
                    .append(",\"r\":").append(jstr(s.r))
                    .append(",\"s\":").append(s.s == null ? "null" : s.s)
                    .append(",\"e\":").append(s.e == null ? "null" : s.e)
                    .append(",\"sec\":").append(s.sec);
            if (s.live) b.append(",\"live\":1");
            b.append('}');
        }
        b.append("],\"updated\":").append(jstr(Instant.now().toString())).append('}');
        try {
            writeText(INDEX, b.toString());
        } catch (Exception e) {
            log("⚠ 索引写入失败：" + e.getMessage());
        }
    }

    static String jstr(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    // ================= 扫描 =================
    static class Save { String name; int sec; String last = ""; }
    static class InstStat { String name, root; List<Save> saves = new ArrayList<>(); }

    static int worldTicks(Path worldDir) {
        Path stats = worldDir.resolve("stats");
        if (!Files.isDirectory(stats)) return 0;
        int ticks = 0;
        List<Path> files;
        try (Stream<Path> s = Files.list(stats)) {
            files = s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".json"))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            return 0;
        }
        for (Path f : files) {
            String txt = readText(f);
            if (txt == null) continue;
            for (String key : STAT_KEYS) {
                Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(txt);
                if (m.find()) {
                    long n;
                    try { n = Long.parseLong(m.group(1)); } catch (Exception e) { continue; }
                    if (n > 0) {
                        if (n > ticks) ticks = (int) Math.min(Integer.MAX_VALUE, n);
                        break;
                    }
                }
            }
        }
        return ticks;
    }

    static List<Save> savesOf(Path instDir) {
        List<Save> res = new ArrayList<>();
        Path saves = instDir.resolve("saves");
        if (!Files.isDirectory(saves)) return res;
        for (Path d : listDirs(saves)) {
            Save w = new Save();
            w.name = d.getFileName().toString();
            w.sec = (int) Math.floor(worldTicks(d) / 20.0);
            try {
                long mt = Files.getLastModifiedTime(d.resolve("level.dat")).toMillis();
                w.last = dayKey(mt);
            } catch (Exception ignore) { }
            res.add(w);
        }
        return res;
    }

    // ================= 汇总结构 =================
    static class InstRow { String name, root; double sec, stat; String last = ""; boolean removed; }
    static class SaveRow { String inst, root, name, last = ""; double sec; }

    static class Stat {
        double totalSess, totalStat, week7, week30, today, yesterday;
        int dayCount, sessions, rootCount;
        String firstDay = "", lastDay = "";
        List<InstRow> instRows = new ArrayList<>();
        List<SaveRow> saveRows = new ArrayList<>();
        List<Recent> recent = new ArrayList<>();
        Map<String, Long> dayTotals = new HashMap<>();
        Map<String, Map<String, Long>> dayInst = new HashMap<>();
        LocalDateTime updated = LocalDateTime.now();
    }

    // ================= 主流程 =================
    static void run(long t0) throws Exception {
        mcRoots();
        if (ROOTS.isEmpty()) {
            log("✗ 找不到 Minecraft 根目录（config.ini 没配，PCL 的 Setup.ini 里也没读到）");
            System.exit(1);
            return;
        }
        buildAliases();
        log("游戏目录共 " + ROOTS.size() + " 个");

        List<Sess> idx = loadIndex();
        // 旧版索引没有 r 字段：归给第一个目录，免得同一份日志被算两遍
        String firstKey = rootKey(ROOTS.get(0));
        for (Sess s : idx) if (s.r == null || s.r.isEmpty()) s.r = firstKey;

        Set<String> known = new HashSet<>();
        for (Sess s : idx) known.add(sessKey(s));

        List<Sess> liveSessions = new ArrayList<>();
        int added = 0;
        List<InstStat> instStats = new ArrayList<>();

        for (Path root : ROOTS) {
            String rk = rootKey(root);
            for (Path inst : listDirs(root.resolve("versions"))) {
                String instName = inst.getFileName().toString();
                Path logDir = inst.resolve("logs");

                // 1) 会话日志（.log.gz，解析首尾时间戳）
                if (Files.isDirectory(logDir)) {
                    List<Path> files;
                    try (Stream<Path> s = Files.list(logDir)) {
                        files = s.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}-\\d+\\.log\\.gz"))
                                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                                .collect(Collectors.toList());
                    } catch (Exception e) {
                        files = new ArrayList<>();
                    }
                    for (Path f : files) {
                        String n = f.getFileName().toString();
                        if (known.contains(rk + "|" + instName + "|" + n)) continue;
                        String txt;
                        try (GZIPInputStream gz = new GZIPInputStream(Files.newInputStream(f))) {
                            txt = new String(readAll(gz), UTF8);
                        } catch (Exception e) {
                            continue;
                        }
                        int[] t = parseTimes(txt);
                        Sess s = new Sess();
                        s.r = rk;
                        s.i = instName;
                        s.f = n;
                        s.d = n.substring(0, 10);
                        s.s = t == null ? null : t[0];
                        s.e = t == null ? null : t[1];
                        s.sec = sessionSec(s.s, s.e);
                        idx.add(s);
                        known.add(rk + "|" + instName + "|" + n);
                        added++;
                    }
                }

                // 2) 存档统计（累计，每次重读）
                InstStat st = new InstStat();
                st.name = instName;
                st.root = rk;
                st.saves = savesOf(inst);
                instStats.add(st);

                // 3) latest.log：还在进行 / 最近一次还没归档的会话（现算，不进索引）
                try {
                    Path lp = logDir.resolve("latest.log");
                    if (Files.exists(lp)) {
                        String txt = readText(lp);
                        int[] t = parseTimes(txt);
                        int sec = sessionSec(t == null ? null : t[0], t == null ? null : t[1]);
                        if (sec > 0) {
                            Sess s = new Sess();
                            s.r = rk;
                            s.i = instName;
                            s.d = dayKey(Files.getLastModifiedTime(lp).toMillis());
                            s.s = t[0];
                            s.e = t[1];
                            s.sec = sec;
                            s.live = true;
                            liveSessions.add(s);
                        }
                    }
                } catch (Exception ignore) { }
            }
        }

        // 排序：日期 + 小时
        idx.sort(Comparator.comparing((Sess s) -> s.d + pad((s.s == null ? 0 : s.s) / 3600)));
        saveIndex(idx);
        log("会话索引：共 " + idx.size() + " 条（本次新增 " + added + " 条）");

        // 跨目录重名的实例，显示时前面加目录短名，免得两个「1.20.1-forge」混在一起
        Map<String, Set<String>> nameRoots = new HashMap<>();
        for (Sess s : idx) nameRoots.computeIfAbsent(s.i, k -> new HashSet<>()).add(s.r);
        for (InstStat is : instStats) nameRoots.computeIfAbsent(is.name, k -> new HashSet<>()).add(is.root);
        for (Map.Entry<String, Set<String>> e : nameRoots.entrySet()) {
            if (e.getValue().size() > 1) DUP_INST.add(e.getKey());
        }

        // ---------- 汇总 ----------
        // latest.log 的会话若已归档成 .gz（同目录同实例、起始时间相近）就跳过，避免重复计数
        List<Sess> allSessions = new ArrayList<>(idx);
        for (Sess l : liveSessions) {
            boolean dup = false;
            for (Sess s : idx) {
                if (Objects.equals(s.r, l.r) && Objects.equals(s.i, l.i)
                        && Math.abs((s.s == null ? 0 : s.s) - (l.s == null ? 0 : l.s)) < 120) {
                    dup = true;
                    break;
                }
            }
            if (!dup) allSessions.add(l);
        }

        Stat st = new Stat();
        st.rootCount = ROOTS.size();
        Map<String, Long> dayTotals = new HashMap<>();
        Map<String, Map<String, Long>> dayInst = new HashMap<>();
        Map<String, Long> instSess = new HashMap<>();
        Map<String, String> instLast = new HashMap<>();

        for (Sess s : allSessions) {
            long sec = Math.max(0, s.sec);
            String k = s.r + "|" + s.i;      // 目录 + 实例，跨目录同名的实例不会并成一条
            dayTotals.merge(s.d, sec, Long::sum);
            dayInst.computeIfAbsent(s.d, x -> new HashMap<>()).merge(k, sec, Long::sum);
            instSess.merge(k, sec, Long::sum);
            String prev = instLast.get(k);
            if (prev == null || s.d.compareTo(prev) > 0) instLast.put(k, s.d);
            st.totalSess += sec;
        }
        st.dayTotals = dayTotals;
        st.dayInst = dayInst;
        st.sessions = allSessions.size();

        List<String> days = new ArrayList<>(dayTotals.keySet());
        Collections.sort(days);
        st.dayCount = days.size();
        st.firstDay = days.isEmpty() ? "" : days.get(0);
        st.lastDay = days.isEmpty() ? "" : days.get(days.size() - 1);

        LocalDate now = LocalDate.now();
        st.today = dayTotals.getOrDefault(dayKey(now), 0L);
        st.yesterday = dayTotals.getOrDefault(dayKey(now.minusDays(1)), 0L);
        for (int i = 0; i < 7; i++) st.week7 += dayTotals.getOrDefault(dayKey(now.minusDays(i)), 0L);
        for (int i = 0; i < 30; i++) st.week30 += dayTotals.getOrDefault(dayKey(now.minusDays(i)), 0L);

        // 存档榜
        for (InstStat is : instStats) {
            for (Save w : is.saves) {
                if (w.sec > 0) {
                    SaveRow r = new SaveRow();
                    r.inst = is.name;
                    r.root = is.root;
                    r.name = w.name;
                    r.sec = w.sec;
                    r.last = w.last;
                    st.saveRows.add(r);
                }
                st.totalStat += w.sec;
            }
        }
        st.saveRows.sort((a, b) -> Double.compare(b.sec, a.sec));

        // 实例榜：会话口径为主，存档统计作对照
        for (Map.Entry<String, Long> e : instSess.entrySet()) {
            InstRow r = new InstRow();
            r.root = rootOfKey(e.getKey());
            r.name = instOfKey(e.getKey());
            r.sec = e.getValue();
            r.last = instLast.getOrDefault(e.getKey(), "");
            st.instRows.add(r);
        }
        for (InstStat is : instStats) {
            double sum = 0;
            for (Save w : is.saves) sum += w.sec;
            InstRow row = null;
            for (InstRow r : st.instRows) if (is.root.equals(r.root) && is.name.equals(r.name)) { row = r; break; }
            if (row != null) row.stat = sum;
            else if (sum > 0) {
                InstRow r = new InstRow();
                r.root = is.root;
                r.name = is.name;
                r.sec = 0;
                r.stat = sum;
                st.instRows.add(r);
            }
        }
        for (InstRow r : st.instRows) if (r.stat < 0) r.stat = 0;
        // 实例的 versions 文件夹已经不在了 → 标记「已移除」：历史时长保留，界面要标出来
        for (InstRow r : st.instRows) {
            if (r.root == null || r.root.isEmpty() || r.name == null || r.name.isEmpty()) {
                r.removed = true;
                continue;
            }
            try {
                r.removed = !Files.isDirectory(Paths.get(r.root).resolve("versions").resolve(r.name));
            } catch (Exception e) {
                r.removed = true;
            }
        }
        st.instRows.sort((a, b) -> Double.compare(Math.max(b.sec, b.stat), Math.max(a.sec, a.stat)));

        // 最近启动的实例：只挑 PCL 当前游戏目录里、versions 文件夹还在的，主页上点一下就能启动
        if (!ROOTS.isEmpty()) {
            Path pclRoot = ROOTS.get(0);
            String pk = rootKey(pclRoot);
            List<Sess> desc = new ArrayList<>(allSessions);
            desc.sort((a, b) -> {
                int c = b.d.compareTo(a.d);
                return c != 0 ? c : Integer.compare(b.s == null ? 0 : b.s, a.s == null ? 0 : a.s);
            });
            Set<String> seenInst = new HashSet<>();
            for (Sess s : desc) {
                if (st.recent.size() >= 4) break;
                if (s.i == null || s.i.isEmpty() || !pk.equals(s.r)) continue;
                if (!seenInst.add(s.i)) continue;
                if (!Files.isDirectory(pclRoot.resolve("versions").resolve(s.i))) continue;
                Recent r = new Recent();
                r.name = s.i;
                r.root = s.r;
                r.when = s.d.length() >= 10 ? s.d.substring(5) : s.d;
                if (s.s != null) r.when += " " + pad(s.s / 3600) + ":" + pad((s.s % 3600) / 60);
                r.sec = Math.max(0, s.sec);
                r.live = s.live;
                st.recent.add(r);
            }
        }

        writeHomepage(st);
        writePanel(st);
        log("主页：" + HOME + (PCL_CUSTOMS.isEmpty() ? "（未接入 PCL）" : "（已同步到 " + PCL_CUSTOMS.size() + " 个 PCL）"));
        log("面板：" + PANEL);
        log(String.format(Locale.ROOT, "用时 %.1f 秒", (System.currentTimeMillis() - t0) / 1000.0));
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    // ================= 主页 XAML =================
    static String row(String label, String right, boolean dim, boolean strong) {
        String col = dim ? " Foreground=\"{DynamicResource ColorBrush4}\""
                : (strong ? " Foreground=\"{DynamicResource ColorBrush1}\" FontWeight=\"Bold\"" : "");
        return "            <Grid Margin=\"0,5,0,5\">\n"
                + "                <Grid.ColumnDefinitions><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"Auto\" /></Grid.ColumnDefinitions>\n"
                + "                <TextBlock FontSize=\"13\"" + col + " TextTrimming=\"CharacterEllipsis\" Text=\"" + esc(label) + "\" />\n"
                + "                <TextBlock Grid.Column=\"1\" FontSize=\"13\" Margin=\"12,0,0,0\"" + col + " Text=\"" + esc(right) + "\" />\n"
                + "            </Grid>";
    }

    static String row(String label, String right) { return row(label, right, false, false); }

    /** 排行榜两行条目：序号 + 名称/副标题 + 右侧加粗时长。 */
    static String statRow(int rank, String name, String sub, String dur) {
        return "        <Grid Margin=\"0,6,0,6\">\n"
                + "            <Grid.ColumnDefinitions><ColumnDefinition Width=\"Auto\" /><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"Auto\" /></Grid.ColumnDefinitions>\n"
                + "            <TextBlock Grid.Column=\"0\" FontSize=\"12\" FontWeight=\"Bold\" VerticalAlignment=\"Center\" Margin=\"0,0,8,0\" Foreground=\"{DynamicResource ColorBrush3}\" Text=\"" + rank + "\" />\n"
                + "            <StackPanel Grid.Column=\"1\">\n"
                + "                <TextBlock FontSize=\"13\" TextTrimming=\"CharacterEllipsis\" Text=\"" + esc(name) + "\" />\n"
                + "                <TextBlock FontSize=\"11\" Margin=\"0,2,0,0\" Foreground=\"{DynamicResource ColorBrush4}\" TextTrimming=\"CharacterEllipsis\" Text=\"" + esc(sub) + "\" />\n"
                + "            </StackPanel>\n"
                + "            <TextBlock Grid.Column=\"2\" FontSize=\"13\" FontWeight=\"Bold\" VerticalAlignment=\"Center\" Margin=\"10,0,0,0\" Text=\"" + esc(dur) + "\" />\n"
                + "        </Grid>";
    }

    static String buildCard(Stat st) {
        String[] wd = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
        String todayName = wd[LocalDate.now().getDayOfWeek().getValue() % 7];
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Grid.Column=\"0\" Grid.Row=\"0\" Title=\"总游戏时长\" Margin=\"0,0,8,0\" VerticalAlignment=\"Stretch\">");
        L.add("    <StackPanel Margin=\"25,40,25,15\">");
        L.add("        <TextBlock FontSize=\"26\" FontWeight=\"Bold\" HorizontalAlignment=\"Center\" Foreground=\"{DynamicResource ColorBrush1}\" Text=\"" + esc(fmtDur(st.totalSess)) + "\" />");
        L.add("        <TextBlock FontSize=\"11\" HorizontalAlignment=\"Center\" Margin=\"0,5,0,0\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\""
                + esc("共 " + st.sessions + " 次启动 · 折合 " + (long) Math.floor(st.totalSess / MC_DAY) + " 个游戏日"
                + (st.rootCount > 1 ? " · " + st.rootCount + " 个目录" : "")) + "\" />");
        L.add("        <StackPanel Margin=\"4,14,4,0\">");
        L.add(row("今天（" + todayName + "）", fmtDur(st.today)));
        L.add(row("昨天", fmtDur(st.yesterday)));
        L.add(row("近 7 天", fmtDur(st.week7)));
        L.add(row("近 30 天", fmtDur(st.week30)));
        L.add("        </StackPanel>");
        L.add("        <TextBlock FontSize=\"11\" Foreground=\"{DynamicResource ColorBrush4}\" HorizontalAlignment=\"Center\" Margin=\"0,14,0,0\" TextWrapping=\"Wrap\" Text=\""
                + esc("更新于 " + pad(st.updated.getHour()) + ":" + pad(st.updated.getMinute())) + "\" />");
        L.add("        <Grid Margin=\"0,10,0,0\">");
        L.add("            <Grid.ColumnDefinitions><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"*\" /></Grid.ColumnDefinitions>");
        L.add("            <local:MyButton Grid.Column=\"0\" Height=\"34\" Margin=\"0,0,4,0\" Text=\"更新统计\" EventType=\"打开文件\" EventData=\"wscript.exe|"
                + esc(DIR.resolve("refresh.vbs").toString()) + "\" ToolTip=\"扫描存档与会话日志，重算全部数字（静默，约 1 秒）\" />");
        L.add("            <local:MyButton Grid.Column=\"1\" Height=\"34\" Margin=\"4,0,4,0\" Text=\"刷新主页\" EventType=\"刷新主页\" EventData=\"\" ToolTip=\"统计算完后点这个，让 PCL 重新读取数字\" />");
        L.add("            <local:MyButton Grid.Column=\"2\" Height=\"34\" Margin=\"4,0,0,0\" Text=\"完整面板\" EventType=\"打开文件\" EventData=\""
                + esc(PANEL.toString()) + "\" ToolTip=\"打开日历热力图 / 每实例 / 每存档明细（本地网页）\" />");
        L.add("        </Grid>");
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static String buildRight(Stat st) {
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Grid.Column=\"1\" Grid.Row=\"0\" Title=\"最近启动\" Margin=\"8,0,0,0\" VerticalAlignment=\"Stretch\">");
        L.add("    <StackPanel Margin=\"25,40,25,15\" VerticalAlignment=\"Center\">");
        if (st.recent.isEmpty()) {
            L.add("        <TextBlock FontSize=\"13\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\"还没读到启动记录\" />");
        }
        for (int i = 0; i < st.recent.size(); i++) {
            Recent r = st.recent.get(i);
            long total = 0;
            for (InstRow ir : st.instRows) {
                if (Objects.equals(ir.root, r.root) && Objects.equals(ir.name, r.name)) {
                    total = (long) Math.max(ir.sec, ir.stat);
                    break;
                }
            }
            String info = "最近 " + r.when + (total > 0 ? " · 共 " + fmtZip(total) : "");
            L.add("        <local:MyListItem Margin=\"-5," + (i == 0 ? "0" : "12") + ",-5,0\" Title=\"" + esc(r.name)
                    + "\" Info=\"" + esc(info) + "\" EventType=\"启动游戏\" EventData=\"" + esc(r.name)
                    + "\" Type=\"Clickable\" />");
        }
        if (!st.recent.isEmpty()) {
            L.add("        <TextBlock FontSize=\"11\" Margin=\"0,16,0,0\" HorizontalAlignment=\"Center\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\"点一下就启动，不用回版本列表\" />");
        }
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static String buildInstCard(Stat st) {
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Grid.Column=\"0\" Grid.Row=\"0\" Title=\"整合包时长排名\" Margin=\"0,0,8,0\" VerticalAlignment=\"Stretch\">");
        L.add("    <StackPanel Margin=\"25,40,23,15\">");
        if (st.instRows.isEmpty()) L.add("        <TextBlock FontSize=\"13\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\"还没有记录\" />");
        int show = Math.min(5, st.instRows.size());
        for (int i = 0; i < show; i++) {
            InstRow r = st.instRows.get(i);
            double sec = Math.max(r.sec, r.stat);
            String sub = r.last.isEmpty() ? "" : "最近 " + r.last.substring(5);
            if (r.removed) sub = sub.isEmpty() ? "已移除" : sub + " · 已移除";
            L.add(statRow(i + 1, instLabel(r.root, r.name), sub, fmtDur(sec)));
        }
        if (st.instRows.size() > show) {
            int rest = 0, restRemoved = 0;
            double restSec = 0;
            for (int i = show; i < st.instRows.size(); i++) {
                InstRow r = st.instRows.get(i);
                rest++;
                if (r.removed) restRemoved++;
                restSec += Math.max(r.sec, r.stat);
            }
            String txt = "其余 " + rest + " 个 · 共 " + fmtDur(restSec)
                    + (restRemoved > 0 ? "（含已移除 " + restRemoved + " 个）" : "");
            L.add("        <TextBlock FontSize=\"11\" Margin=\"0,10,0,0\" Foreground=\"{DynamicResource ColorBrush4}\" TextWrapping=\"Wrap\" Text=\"" + esc(txt) + "\" />");
        }
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static String buildSaveCard(Stat st) {
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Grid.Column=\"1\" Grid.Row=\"0\" Title=\"存档时长排名\" Margin=\"8,0,0,0\" VerticalAlignment=\"Stretch\">");
        L.add("    <StackPanel Margin=\"25,40,23,15\">");
        if (st.saveRows.isEmpty()) L.add("        <TextBlock FontSize=\"13\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\"没读到存档统计\" />");
        int show = Math.min(5, st.saveRows.size());
        for (int i = 0; i < show; i++) {
            SaveRow r = st.saveRows.get(i);
            String inst = instLabel(r.root, r.inst);
            String sub = r.last.isEmpty() ? inst : (inst.isEmpty() ? "最近 " + r.last.substring(5) : inst + " · 最近 " + r.last.substring(5));
            L.add(statRow(i + 1, r.name, sub, fmtDur(r.sec)));
        }
        if (st.saveRows.size() > show) {
            int rest = 0;
            double restSec = 0;
            for (int i = show; i < st.saveRows.size(); i++) {
                SaveRow r = st.saveRows.get(i);
                rest++;
                restSec += r.sec;
            }
            String txt = "其余 " + rest + " 个 · 共 " + fmtDur(restSec);
            L.add("        <TextBlock FontSize=\"11\" Margin=\"0,10,0,0\" Foreground=\"{DynamicResource ColorBrush4}\" TextWrapping=\"Wrap\" Text=\"" + esc(txt) + "\" />");
        }
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static void writeHomepage(Stat st) {
        String t = readText(HOME);
        if (t == null) t = "";
        int a = t.indexOf(X0), b = t.indexOf(X1);
        // 静态部分（横幅、常用网址）以模板为准：改 PCL主页.tpl.xaml 就能直接生效，
        // 不用删掉 PCL主页.xaml 再重新生成；统计块每次重算。
        String head = null, tail = null;
        String tpl = readText(XAML_TPL);
        if (tpl != null) {
            int ta = tpl.indexOf(X0), tb = tpl.indexOf(X1);
            if (ta >= 0 && tb > ta) {
                head = tpl.substring(0, ta);
                tail = tpl.substring(tb + X1.length());
            }
        }
        if (head == null) {
            if (a < 0 || b < 0 || b < a) {
                log("✗ 主页模板里找不到统计卡片标记，跳过写入");
                return;
            }
            head = t.substring(0, a);
            tail = t.substring(b + X1.length());
        }
        String block = X0 + "\n"
                + "<Grid Margin=\"0,0,0,15\">\n"
                + "    <Grid.ColumnDefinitions><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"*\" /></Grid.ColumnDefinitions>\n"
                + "    <Grid.RowDefinitions><RowDefinition Height=\"Auto\" /></Grid.RowDefinitions>\n"
                + buildCard(st) + "\n\n" + buildRight(st) + "\n"
                + "</Grid>\n"
                + "<Grid Margin=\"0,0,0,15\">\n"
                + "    <Grid.ColumnDefinitions><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"*\" /></Grid.ColumnDefinitions>\n"
                + "    <Grid.RowDefinitions><RowDefinition Height=\"Auto\" /></Grid.RowDefinitions>\n"
                + buildInstCard(st) + "\n\n" + buildSaveCard(st) + "\n"
                + "</Grid>\n"
                + X1;
        String outText = head + block + tail;
        try {
            writeText(HOME, outText);
        } catch (Exception e) {
            log("⚠ 主页写入失败：" + e.getMessage());
            return;
        }
        if (PCL_CUSTOMS.isEmpty()) {
            log("· 没有 PCL，主页只写在本目录，未同步");
            return;
        }
        // 装了多个 PCL 就每个都写一份，谁打开都能看到同样的数字
        for (Path dst : PCL_CUSTOMS) {
            try {
                Path tmp = Paths.get(dst.toString() + ".tmp");
                Files.createDirectories(dst.getParent());
                writeText(tmp, outText);
                try {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception e) {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                log("⚠ 主页同步到 " + dst + " 失败：" + e.getMessage());
            }
        }
    }

    // ================= 面板 HTML =================
    static void writePanel(Stat st) {
        String tpl = readText(TPL);
        if (tpl == null) {
            log("⚠ 找不到 panel.tpl.html，跳过面板生成");
            return;
        }
        List<String> days = new ArrayList<>(st.dayTotals.keySet());
        Collections.sort(days);
        long maxDay = 1;
        for (String d : days) maxDay = Math.max(maxDay, st.dayTotals.get(d));

        // 日历数据：{"yyyy-MM-dd":{"t":秒,"i":[["实例",秒],...]}, ...}
        StringBuilder cal = new StringBuilder("{");
        for (String d : days) {
            long v = st.dayTotals.getOrDefault(d, 0L);
            if (v <= 0) continue;
            if (cal.length() > 1) cal.append(",");
            cal.append(jsStr(d)).append(":{\"t\":").append(v).append(",\"i\":[");
            Map<String, Long> per = st.dayInst.getOrDefault(d, new HashMap<>());
            List<Map.Entry<String, Long>> es = new ArrayList<>(per.entrySet());
            es.sort((x, y) -> Long.compare(y.getValue(), x.getValue()));
            for (int j = 0; j < es.size(); j++) {
                if (j > 0) cal.append(",");
                cal.append("[").append(jsStr(keyLabel(es.get(j).getKey()))).append(",").append(es.get(j).getValue()).append("]");
            }
            cal.append("]}");
        }
        cal.append("}");

        // 实例表（前 5 行直接显示，其余折叠）
        StringBuilder instHtml = new StringBuilder();
        StringBuilder instMore = new StringBuilder();
        long maxInst = 1;
        for (InstRow r : st.instRows) maxInst = Math.max(maxInst, (long) Math.max(r.sec, r.stat));
        for (int i = 0; i < st.instRows.size(); i++) {
            InstRow r = st.instRows.get(i);
            long sec = (long) Math.max(r.sec, r.stat);
            int pct = (int) Math.round(sec * 100.0 / maxInst);
            StringBuilder row = new StringBuilder();
            row.append("<tr><td class=\"rank\">").append(i + 1).append("</td><td class=\"name\">")
                    .append(esc(instLabel(r.root, r.name)));
            if (r.removed) row.append("<span class=\"tag\">已移除</span>");
            row.append("</td><td><span class=\"bar\"><i style=\"width:").append(pct)
                    .append("%\"></i></span></td><td class=\"num\">").append(fmtDur(sec))
                    .append("</td><td class=\"num dim\">").append(r.last.isEmpty() ? "—" : esc(r.last))
                    .append("</td></tr>\n");
            (i < 5 ? instHtml : instMore).append(row);
        }
        if (st.instRows.isEmpty()) instHtml.append("<tr><td colspan=\"5\" class=\"empty\">还没有记录</td></tr>\n");

        // 存档表
        StringBuilder saveHtml = new StringBuilder();
        StringBuilder saveMore = new StringBuilder();
        long maxSave = 1;
        for (SaveRow r : st.saveRows) maxSave = Math.max(maxSave, (long) r.sec);
        for (int i = 0; i < st.saveRows.size(); i++) {
            SaveRow r = st.saveRows.get(i);
            int pct = (int) Math.round(r.sec * 100.0 / maxSave);
            StringBuilder row = new StringBuilder();
            row.append("<tr><td class=\"rank\">").append(i + 1).append("</td><td class=\"name\">")
                    .append(esc(r.name)).append("</td><td class=\"dim\">")
                    .append(esc(instLabel(r.root, r.inst))).append("</td><td><span class=\"bar\"><i style=\"width:")
                    .append(pct).append("%\"></i></span></td><td class=\"num\">").append(fmtDur(r.sec))
                    .append("</td><td class=\"num dim\">").append(r.last.isEmpty() ? "—" : esc(r.last))
                    .append("</td></tr>\n");
            (i < 5 ? saveHtml : saveMore).append(row);
        }
        if (st.saveRows.isEmpty()) saveHtml.append("<tr><td colspan=\"6\" class=\"empty\">没读到存档统计</td></tr>\n");

        // 最近 60 天明细（前 14 天直接显示，其余折叠）
        StringBuilder dayHtml = new StringBuilder();
        StringBuilder dayMore = new StringBuilder();
        String[] wdNames = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        List<String> rev = new ArrayList<>(days);
        Collections.reverse(rev);
        for (int i = 0; i < Math.min(60, rev.size()); i++) {
            String d = rev.get(i);
            long v = st.dayTotals.getOrDefault(d, 0L);
            int pct = (int) Math.round(v * 100.0 / maxDay);
            Map<String, Long> per = st.dayInst.getOrDefault(d, new HashMap<>());
            List<Map.Entry<String, Long>> es = new ArrayList<>(per.entrySet());
            es.sort((x, y) -> Long.compare(y.getValue(), x.getValue()));
            StringBuilder chips = new StringBuilder();
            for (Map.Entry<String, Long> e : es) {
                chips.append("<span class=\"chip\">").append(esc(keyLabel(e.getKey())))
                        .append("<b>").append(fmtShort(e.getValue())).append("</b></span>");
            }
            String wd = wdNames[LocalDate.parse(d).getDayOfWeek().getValue() - 1];
            StringBuilder item = new StringBuilder();
            item.append("<div class=\"dayitem\"><div class=\"daymain\"><span class=\"d\">").append(d)
                    .append("<em class=\"wd\">").append(wd).append("</em></span><span class=\"b\"><i style=\"width:")
                    .append(pct).append("%\"></i></span><span class=\"num\">").append(fmtDur(v))
                    .append("</span></div><div class=\"dayinst\">").append(chips).append("</div></div>\n");
            (i < 14 ? dayHtml : dayMore).append(item);
        }
        if (rev.isEmpty()) dayHtml.append("<div class=\"empty\">还没有记录</div>\n");

        String updated = st.updated.format(DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss"));
        String html = tpl
                .replace("{{TOTAL}}", esc(fmtDur(st.totalSess)))
                .replace("{{SESSIONS}}", String.valueOf(st.sessions))
                .replace("{{DAYCOUNT}}", String.valueOf(st.dayCount))
                .replace("{{FIRST}}", st.firstDay.isEmpty() ? "" : "（" + st.firstDay + " 起）")
                .replace("{{GAMEDAYS}}", String.valueOf((long) Math.floor(st.totalSess / MC_DAY)))
                .replace("{{TODAY}}", esc(fmtDur(st.today)))
                .replace("{{YESTERDAY}}", esc(fmtDur(st.yesterday)))
                .replace("{{WEEK7}}", esc(fmtDur(st.week7)))
                .replace("{{WEEK30}}", esc(fmtDur(st.week30)))
                .replace("{{ROOTS}}", st.rootCount > 1 ? " · " + st.rootCount + " 个游戏目录" : "")
                .replace("{{CAL}}", cal.toString())
                .replace("{{TODAY_KEY}}", dayKey(st.updated.toLocalDate()))
                .replace("{{INST_COUNT}}", String.valueOf(st.instRows.size()))
                .replace("{{SAVE_COUNT}}", String.valueOf(st.saveRows.size()))
                .replace("{{INST}}", instHtml.toString())
                .replace("{{INST_MORE}}", instMore.toString())
                .replace("{{SAVE}}", saveHtml.toString())
                .replace("{{SAVE_MORE}}", saveMore.toString())
                .replace("{{DAYS}}", dayHtml.toString())
                .replace("{{DAYS_MORE}}", dayMore.toString())
                .replace("{{UPDATED}}", esc(updated));

        try {
            writeText(PANEL, html);
        } catch (Exception e) {
            log("⚠ 面板写入失败：" + e.getMessage());
        }
    }

    // ================= 极简 JSON 解析（够用即可） =================
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) { this.s = s; }

        static Object parse(String txt) {
            Json p = new Json(txt);
            Object v = p.value();
            p.ws();
            return v;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() {
            ws();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            switch (c) {
                case '{': return obj();
                case '[': return arr();
                case '"': return str();
                case 't': i += 4; return Boolean.TRUE;
                case 'f': i += 5; return Boolean.FALSE;
                case 'n': i += 4; return null;
                default: return num();
            }
        }

        private Map<String, Object> obj() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; // {
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (i < s.length()) {
                ws();
                String k = str();
                ws();
                if (i < s.length() && s.charAt(i) == ':') i++;
                m.put(k, value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') i++;
                break;
            }
            return m;
        }

        private List<Object> arr() {
            List<Object> l = new ArrayList<>();
            i++; // [
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
            while (i < s.length()) {
                l.add(value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') i++;
                break;
            }
            return l;
        }

        private String str() {
            ws();
            if (i >= s.length() || s.charAt(i) != '"') return "";
            i++;
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: b.append(e);
                    }
                } else {
                    b.append(c);
                }
            }
            return b.toString();
        }

        private Object num() {
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String t = s.substring(st, i);
            if (t.isEmpty()) return 0L;
            try {
                if (t.contains(".") || t.contains("e") || t.contains("E")) return Double.parseDouble(t);
                return Long.parseLong(t);
            } catch (Exception e) {
                return 0L;
            }
        }
    }
}
