package com.oshare.airdrop;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings page, as data: which controls to draw, in which order, and what saving does.
 *
 * <p>This class contains no Android type on purpose. The Activity that shows this page is a
 * renderer — it walks {@link #sections()}, adds one row per {@link Setting}, and calls
 * {@link #set} when a control changes — so everything that can be wrong about the page can
 * be wrong here instead of in a simulator: a control drawn for a kind that does not exist, a
 * default that is not inside its own range, a save that stores something the next launch
 * cannot read.
 *
 * <p># The table is the page
 *
 * <p>Nothing here lists the settings. {@link #open} asks the library for the catalog and for
 * the stored values, and the two are put side by side. Adding a row to the Rust table makes a
 * control appear without an edit here; removing one makes it disappear. The one thing that
 * has to be kept by hand is {@link #sectionOf}: which heading a key belongs under. A key
 * whose prefix no heading claims lands in {@link #UNSORTED}, and the JVM check asserts that
 * section is empty — so a new key forces a decision instead of silently appearing at the
 * bottom of a page as "其他".
 *
 * <p># Validation happens twice, and that is not duplication
 *
 * <p>{@link Setting#problem()} refuses a value before a byte is written, so the page can put
 * the message under the field that caused it. The library refuses the same value again at
 * {@link #save}, from the same table, on the other side of the boundary. The two are
 * independent implementations of one contract: if they ever disagree the save fails loudly
 * rather than storing something unreadable, and the JVM check feeds every violating value to
 * both and asserts they both refuse it.
 */
public final class SettingsScreen {
    /** Which widget the page draws for a value. */
    public enum Control {
        /** One switch. */
        SWITCH,
        /** A whole number inside {@link Setting#min()}..{@link Setting#max()}. */
        NUMBER,
        /** One of {@link Setting#options()}, drawn as a spinner. */
        CHOICE,
        /** Free text of at most {@link Setting#maxLength()} characters. */
        TEXT
    }

    /** The heading a key with no claimed prefix falls under. Never shown when empty. */
    public static final String UNSORTED = "其他";

    /** One row of the page: a key, its control, its wording, and the value being edited. */
    public static final class Setting {
        private final String key;
        private final Control control;
        private final String defaultValue;
        private final String title;
        private final String summary;
        private final String unit;
        private final long min;
        private final long max;
        private final int maxLength;
        private final List<String> options;
        private String value;

        private Setting(
                String key,
                Control control,
                String defaultValue,
                String title,
                String summary,
                String unit,
                long min,
                long max,
                int maxLength,
                List<String> options) {
            this.key = key;
            this.control = control;
            this.defaultValue = defaultValue;
            this.title = title;
            this.summary = summary;
            this.unit = unit;
            this.min = min;
            this.max = max;
            this.maxLength = maxLength;
            this.options = Collections.unmodifiableList(options);
            this.value = defaultValue;
        }

        /** Dotted name, the same string the stored file uses. */
        public String key() {
            return key;
        }

        /** The widget to draw. */
        public Control control() {
            return control;
        }

        /** The title line. */
        public String title() {
            return localizedTitle(key, title);
        }

        /** The sentence under the title. */
        public String summary() {
            return localizedSummary(key, summary);
        }

        /** The value being edited, as it would be stored. */
        public String value() {
            return value;
        }

        /** The table's default, for the row's own "restore" action. */
        public String defaultValue() {
            return defaultValue;
        }

        /** Smallest accepted value, for {@link Control#NUMBER}. */
        public long min() {
            return min;
        }

        /** Largest accepted value, for {@link Control#NUMBER}. */
        public long max() {
            return max;
        }

        /** What a number counts, in the person's words; empty for the other kinds. */
        public String unit() {
            return localizedUnit(unit);
        }

        /** Longest accepted text, for {@link Control#TEXT}. */
        public int maxLength() {
            return maxLength;
        }

        /** The options, for {@link Control#CHOICE}. */
        public List<String> options() {
            return options;
        }

        /** The allowed span, worded for a subtitle: "64 MiB – 1 TiB", or "" for a switch. */
        public String range() {
            switch (control) {
                case NUMBER:
                    return format(min) + " – " + format(max);
                case CHOICE:
                    return String.join(" / ", options);
                case TEXT:
                    return L10n.fmt(
                            "最多 %d 个字符",
                            "最多 %d 個字元",
                            "Up to %d characters",
                            "最大 %d 文字",
                            "최대 %d자",
                            maxLength);
                default:
                    return "";
            }
        }

        /**
         * The value read back in a larger unit — "8 GiB", "60 秒" — for the field's hint.
         *
         * <p>Display only, and never parsed: an edit that arrives as "8.0 GiB" must not be
         * turned back into a number, because the text a person types is the number itself.
         */
        public String reading() {
            return reading(value);
        }

        /**
         * The default read back the same way — "8 GiB" for {@code 8589934592}.
         *
         * <p>Separate from {@link #reading} because the two answer different questions, and a
         * dialog that offers to restore a default has to answer the second one. Asking whether
         * to go back to {@code 8589934592} is a question nobody can answer; going back to
         * "8 GiB" is one they can.
         */
        public String defaultReading() {
            return reading(defaultValue);
        }

        private String reading(String text) {
            if (control != Control.NUMBER) {
                return "";
            }
            try {
                return format(Long.parseLong(text.trim()));
            } catch (NumberFormatException notANumber) {
                return "";
            }
        }

        /**
         * Why this value cannot be stored, or null when it can.
         *
         * <p>The wording is the person's, not the contract's: it has to fit under a field.
         */
        public String problem() {
            switch (control) {
                case SWITCH:
                    return isSwitchValue(value)
                            ? null
                            : L10n.tr(
                                    "只能是开或关",
                                    "只能是開或關",
                                    "Must be on or off",
                                    "オンまたはオフのみ指定できます",
                                    "켜기 또는 끄기만 가능합니다");
                case NUMBER: {
                    long number;
                    try {
                        number = Long.parseLong(value.trim());
                    } catch (NumberFormatException notANumber) {
                        return L10n.tr(
                                "要填一个整数",
                                "請輸入整數",
                                "Must be a whole number",
                                "整数を入力してください",
                                "정수를 입력하세요");
                    }
                    if (number < min || number > max) {
                        return L10n.fmt(
                                "要在 %s 之间",
                                "須介於 %s 之間",
                                "Must be between %s",
                                "%s の範囲で入力してください",
                                "%s 범위여야 합니다",
                                range());
                    }
                    return null;
                }
                case CHOICE:
                    return options.contains(value)
                            ? null
                            : L10n.fmt(
                                    "只能是 %s 之一",
                                    "只能是 %s 之一",
                                    "Must be one of: %s",
                                    "%s のいずれかを選択してください",
                                    "%s 중 하나여야 합니다",
                                    String.join(" / ", options));
                default:
                    if (value.length() > maxLength) {
                        return L10n.fmt(
                                "最多 %d 个字符",
                                "最多 %d 個字元",
                                "Up to %d characters",
                                "最大 %d 文字",
                                "최대 %d자",
                                maxLength);
                    }
                    if (value.indexOf('\t') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                        return L10n.tr(
                                "不能包含制表符或换行",
                                "不能包含定位字元或換行",
                                "Cannot contain tabs or line breaks",
                                "タブや改行は含められません",
                                "탭이나 줄바꿈을 포함할 수 없습니다");
                    }
                    return null;
            }
        }

        /**
         * A count written in the unit a person reads it in — "8 GiB", "60 秒", "2500 毫秒".
         *
         * <p>Falls back to the bare number rather than to a unit: a number with the wrong
         * suffix is a lie, and the field next to it already says what is counted.
         */
        private String format(long number) {
            switch (unit) {
                case "bytes":
                    return size(number);
                case "ms":
                    return duration(number);
                default:
                    return Long.toString(number);
            }
        }
    }

    /** A heading and the rows under it. */
    public static final class Section {
        private final String id;
        private final List<Setting> settings = new ArrayList<>();

        private Section(String id) {
            this.id = id;
        }

        /** The heading. */
        public String title() {
            return sectionTitle(id);
        }

        /** One line saying what the heading covers. */
        public String note() {
            return sectionNote(id);
        }

        /**
         * The rows under this heading, in table order.
         *
         * <p>The list is live: a {@link Setting} holds its own value, so changing a control
         * does not reorder anything.
         */
        public List<Setting> settings() {
            return settings;
        }
    }

    private final Path file;
    private final List<Setting> settings = new ArrayList<>();
    private final Map<String, String> loaded = new LinkedHashMap<>();
    private final List<Section> sections = new ArrayList<>();

    private SettingsScreen(Path file) {
        this.file = file;
    }

    /**
     * Reads the catalog and the values stored at {@code file}, and pairs them up.
     *
     * <p>A missing file is not a failure: it is the first launch, and every row shows the
     * table's default. A file that exists and does not parse is refused — the message names
     * the line — because answering with defaults would throw away what the person had set.
     *
     * <p># A file that cannot be read at all is moved aside
     *
     * <p>`EACCES` is a different failure from "does not parse": there is no line to point at,
     * the person did nothing wrong, and the machine will not let us look. Refusing it means
     * every page that needs the table dies at once — the receiving row reads "异常", the
     * feature page turns into a card that says it has nowhere to write, and the settings page
     * offers only a delete button. That happened on a real phone: an install changed the
     * app's uid, the file still belonged to the previous one, and the whole app stopped
     * working over a permission bit.
     *
     * <p>The directory is ours, so the file can be *moved* even when it cannot be opened:
     * rename needs write permission on the directory, not on the file. Moving it aside and
     * reading again leaves a table that works, keeps the old bytes for anyone who wants to
     * look with root, and costs the person his custom settings — which he had already lost,
     * because nothing could read them. {@link #recoveredFrom} records what was moved.
     */
    public static SettingsScreen open(Path file) throws IOException {
        try {
            return read(file);
        } catch (IOException unreadable) {
            Path aside = aside(file);
            try {
                Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException cannotMove) {
                // 改名都不行时没有别的办法：把原来那个错原样抛出去，让页面能说清楚。
                throw unreadable;
            }
            // 挪完再读一遍。文件已经不在了，所以这一遍走的是「首次启动」那条路：
            // 每一行都是默认值，而默认值正是这个类要的答案。
            return read(file);
        }
    }

    /**
     * 那一次读不出来的设置文件被挪到了哪里；没发生过就是 null。
     *
     * <p>页面拿它说一句实话：现在显示的是默认值，原来那份东西还在这个路径下。不说的话，
     * 人看到的是「设置全变回默认了」，而真正发生的事是「那份文件读不出来，被挪开了」。
     *
     * <p># 它读的是磁盘，不是「这次是不是我挪的」
     *
     * <p>这一点是踩过坑才定的。第一版把落点记在一个字段里，只有亲手执行了改名的那个
     * 实例知道；可是这个类在启动时会被读**很多次**——{@link Tuning} 在别的页面之前就先读
     * 一遍，那一次把文件挪走了，等设置页再来读时文件已经不在，于是它拿到一个干净的表，
     * 字段是 null，那句实话永远说不出来（真机上验过：文件确实在
     * {@code .unreadable} 下，页面却一个字没提）。
     *
     * <p>改成看磁盘之后，谁先读、读几次都不影响结论：落点在，就说明发生过这件事。
     */
    public Path recoveredFrom() {
        Path aside = aside(file);
        return Files.exists(aside) ? aside : null;
    }

    /** 挪开时的落点。固定一个名字，因为留一堆用不上的备份比留一个更难解释。 */
    private static Path aside(Path file) {
        return file.resolveSibling(file.getFileName() + ".unreadable");
    }

    private static SettingsScreen read(Path file) throws IOException {
        SettingsScreen screen = new SettingsScreen(file);
        for (Setting setting : catalog()) {
            screen.settings.add(setting);
            screen.loaded.put(setting.key, setting.value);
        }
        String stored = new String(Native.loadSettings(file.toString()), StandardCharsets.UTF_8);
        for (Setting setting : screen.settings) {
            String value = valuesOf(stored).get(setting.key);
            if (value != null) {
                setting.value = value;
                screen.loaded.put(setting.key, value);
            }
        }
        screen.buildSections();
        return screen;
    }

    /**
     * The table with every row at its default, and nothing read from disk.
     *
     * <p>This is what the receiving path falls back to when the file cannot be read at all —
     * a {@code chmod}, a half-written file, an owner that a reinstall changed. Refusing the
     * connection instead would turn "one row is unreadable" into "this phone cannot receive
     * anything", which is a much larger failure than the one that happened: every value on
     * this table already has a default that works.
     *
     * <p>The settings page still shows the failure and still offers to delete the file, so
     * the person can fix what this fallback only papers over. What the fallback buys is that
     * they have a working receiver while they decide.
     */
    public static SettingsScreen defaults(Path file) {
        SettingsScreen screen = new SettingsScreen(file);
        for (Setting setting : catalog()) {
            screen.settings.add(setting);
            screen.loaded.put(setting.key, setting.value);
        }
        screen.buildSections();
        return screen;
    }

    /**
     * The catalog alone, every row at its default.
     *
     * <p>The order is the table's, which is also the order the file is written in.
     */
    public static List<Setting> catalog() {
        String text = new String(Native.settingsCatalog(), StandardCharsets.UTF_8);
        List<Setting> rows = new ArrayList<>();
        for (String line : linesOf(text)) {
            if (line.startsWith("#")) {
                continue;
            }
            rows.add(parse(line));
        }
        return rows;
    }

    /** The page: headings in the order their first row appears. */
    public List<Section> sections() {
        return sections;
    }

    /** The row named {@code key}, or null when the table has no such row. */
    public Setting setting(String key) {
        for (Setting setting : settings) {
            if (setting.key.equals(key)) {
                return setting;
            }
        }
        return null;
    }

    /** Records an edit. Nothing is validated and nothing is written yet. */
    public void set(String key, String text) {
        Setting setting = setting(key);
        if (setting == null) {
            throw new IllegalArgumentException("no such setting: " + key);
        }
        setting.value = text == null ? "" : text;
    }

    /** Puts a row back to the table's default. */
    public void reset(String key) {
        Setting setting = setting(key);
        if (setting == null) {
            throw new IllegalArgumentException("no such setting: " + key);
        }
        setting.value = setting.defaultValue;
    }

    /** Whether anything differs from what was loaded. */
    public boolean dirty() {
        for (Setting setting : settings) {
            if (!setting.value.equals(loaded.get(setting.key))) {
                return true;
            }
        }
        return false;
    }

    /** Drops every edit, back to what the last load or save produced. */
    public void revert() {
        for (Setting setting : settings) {
            setting.value = loaded.get(setting.key);
        }
    }

    /** The text that {@link #save} would store, in table order. */
    public String stored() {
        StringBuilder out = new StringBuilder();
        for (Setting setting : settings) {
            out.append(setting.key).append('=').append(setting.value.trim()).append('\n');
        }
        return out.toString();
    }

    /**
     * Stores the page, or explains why it cannot be.
     *
     * <p>Returns one message per row that is unacceptable, each prefixed with the key, and
     * writes nothing in that case — a page with one bad field must not save the other
     * thirteen, because the person would see a saved page and a wrong value next launch.
     *
     * <p>An empty list means stored. A failure that this class did not predict (the library
     * refusing something {@link Setting#problem()} accepted) comes back as a single message
     * without a key prefix: it means the two sides of the boundary disagree, which is a bug
     * rather than something the person can fix.
     */
    public List<String> save() throws IOException {
        List<String> problems = new ArrayList<>();
        for (Setting setting : settings) {
            String problem = setting.problem();
            if (problem != null) {
                problems.add(setting.key + ": " + problem);
            }
        }
        if (!problems.isEmpty()) {
            return problems;
        }

        String written;
        try {
            written = new String(
                    Native.saveSettings(file.toString(), stored()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException refused) {
            return List.of(refused.getMessage());
        }
        // What the library stored is what the next launch reads, so it becomes the baseline
        // for "dirty" — and a value the library normalized is shown as it will be read.
        for (Setting setting : settings) {
            String value = valuesOf(written).get(setting.key);
            if (value != null) {
                setting.value = value;
                loaded.put(setting.key, value);
            }
        }
        return problems;
    }

    private void buildSections() {
        Map<String, Section> byId = new LinkedHashMap<>();
        for (Setting setting : settings) {
            String id = sectionIdOf(setting.key);
            Section section = byId.get(id);
            if (section == null) {
                section = new Section(id);
                byId.put(id, section);
                sections.add(section);
            }
            section.settings.add(setting);
        }
    }

    private static String sectionIdOf(String key) {
        int dot = key.indexOf('.');
        String prefix = dot < 0 ? key : key.substring(0, dot);
        switch (prefix) {
            case "device":
                return "device";
            case "discover":
            case "discovery":
                return "discovery";
            case "receive":
            case "server":
                return "receive";
            case "client":
            case "http":
                return "send";
            case "log":
                return "log";
            default:
                return "other";
        }
    }

    /** Which heading a key belongs under. A key nobody claims lands in {@link #UNSORTED}. */
    static String sectionOf(String key) {
        return sectionTitle(sectionIdOf(key));
    }

    private static String sectionTitle(String id) {
        switch (id) {
            case "device":
                return L10n.tr("设备", "裝置", "Device", "デバイス", "기기");
            case "discovery":
                return L10n.tr("发现", "探索", "Discovery", "検出", "검색");
            case "receive":
                return L10n.tr("接收", "接收", "Receive", "受信", "수신");
            case "send":
                return L10n.tr("发送", "傳送", "Send", "送信", "전송");
            case "log":
                return L10n.tr("诊断", "診斷", "Diagnostics", "診断", "진단");
            default:
                return L10n.tr(UNSORTED, "其他", "Other", "その他", "기타");
        }
    }

    private static String sectionNote(String id) {
        switch (id) {
            case "device":
                return L10n.tr(
                        "对端在列表里看到的名字。",
                        "對方在列表中看到的名稱。",
                        "How nearby devices see this phone.",
                        "周囲のデバイスに表示される名前と機種情報。",
                        "주변 기기에 표시되는 이름과 모델 정보입니다.");
            case "discovery":
                return L10n.tr(
                        "搜索对端，以及记住哪些设备。",
                        "搜尋對方，以及記住哪些裝置。",
                        "Finding peers and remembering previous names.",
                        "周囲のデバイス検索と履歴の保持。",
                        "주변 기기 검색 및 이전 이름 기억 설정입니다.");
            case "receive":
                return L10n.tr(
                        "别人发给你时等多久、收到哪。",
                        "別人傳給你時要等多久、存到哪裡。",
                        "Where incoming files go and how long to wait.",
                        "受信時の保存先やタイムアウト設定。",
                        "파일을 받을 때의 저장 위치 및 대기 시간입니다.");
            case "send":
                return L10n.tr(
                        "你发给别人时等多久、收多少。",
                        "你傳給別人時要等多久、接收多少。",
                        "Timeouts and limits when sending files.",
                        "送信時のタイムアウトや応答サイズ上限。",
                        "파일을 보낼 때의 시간 제한 및 응답 크기 한도입니다.");
            case "log":
                return L10n.tr(
                        "出问题时日志记到多细。",
                        "發生問題時日誌要記錄多詳細。",
                        "How much detail diagnostic logs record.",
                        "問題発生時に記録する診断ログの詳細度。",
                        "문제 발생 시 진단 로그의 상세 수준입니다.");
            default:
                return L10n.tr(
                        "还没有归类的设置。",
                        "尚未歸類的設定。",
                        "Uncategorized settings.",
                        "未分類の設定。",
                        "분류되지 않은 설정입니다.");
        }
    }

    private static String localizedTitle(String key, String fallback) {
        switch (key) {
            case "device.name":
                return L10n.tr("AirDrop 名称", "AirDrop 名稱", "AirDrop Name", "AirDrop 名", "AirDrop 이름");
            case "device.model":
                return L10n.tr("AirDrop 机型", "AirDrop 機型", "AirDrop Model", "AirDrop モデル", "AirDrop 모델");
            case "receive.media_capabilities":
                return L10n.tr("接收能力声明", "接收能力宣告", "Media Capabilities", "受信メディア対応宣言", "수신 미디어 지원 선언");
            case "receive.directory":
                return L10n.tr("接收文件保存位置", "接收檔案儲存位置", "Save Location", "保存先フォルダ", "수신 파일 저장 위치");
            case "receive.byte_limit":
                return L10n.tr("单次接收上限", "單次接收上限", "Max Transfer Size", "1回の受信上限", "단일 수신 용량 제한");
            case "receive.overwrite":
                return L10n.tr("同名时覆盖", "同名時覆寫", "Overwrite Existing Files", "同名ファイルを上書き", "동일 파일명 덮어쓰기");
            case "receive.follow_oshare":
                return L10n.tr("跟随一加互传接收范围", "跟隨一加互傳接收範圍", "Follow O+Share Visibility", "O+Share の受信範囲に連動", "O+Share 수신 범위 따라가기");
            case "receive.decision_timeout_ms":
                return L10n.tr("等人应答时长", "等待回應時間", "Accept Prompt Timeout", "承認待ちタイムアウト", "수락 응답 대기 시간");
            case "server.read_timeout_ms":
                return L10n.tr("接收超时", "接收逾時", "Receive Timeout", "受信タイムアウト", "수신 시간 초과");
            case "server.handshake_timeout_ms":
                return L10n.tr("握手超时", "交握逾時", "Handshake Timeout", "ハンドシェイクタイムアウト", "핸드셰이크 시간 초과");
            case "client.connect_timeout_ms":
                return L10n.tr("连接超时", "連線逾時", "Connect Timeout", "接続タイムアウト", "연결 시간 초과");
            case "client.read_timeout_ms":
                return L10n.tr("请求超时", "請求逾時", "Request Timeout", "リクエストタイムアウト", "요청 시간 초과");
            case "client.upload_read_timeout_ms":
                return L10n.tr("等待接受超时", "等待接受逾時", "Peer Accept Timeout", "相手承認待ちタイムアウト", "상대방 수락 대기 시간 초과");
            case "http.response_limit":
                return L10n.tr("应答体上限", "回應內容上限", "Response Size Limit", "レスポンスサイズ上限", "응답 본문 크기 제한");
            case "discovery.remembered_peers":
                return L10n.tr("记住的旧实例名", "記住的舊實例名稱", "Remembered Instance Names", "保持する旧インスタンス名数", "기억할 이전 인스턴스 이름 수");
            case "log.level":
                return L10n.tr("日志级别", "日誌層級", "Log Level", "ログレベル", "로그 수준");
            default:
                return fallback;
        }
    }

    private static String localizedSummary(String key, String fallback) {
        switch (key) {
            case "device.name":
                return L10n.tr(
                        "对端在列表里看到的名字。留空则使用系统设备名（蓝牙名称）。",
                        "對方在列表中看到的名稱。留空則使用系統裝置名稱（藍牙名稱）。",
                        "Name shown to nearby devices. Leave blank to use the system device name.",
                        "相手の画面に表示される名前です。空欄の場合は端末名（Bluetooth 名）を使います。",
                        "상대방 목록에 표시되는 이름입니다. 비워 두면 시스템 기기 이름(블루투스 이름)을 사용합니다.");
            case "device.model":
                return L10n.tr(
                        "对端在探测应答里读到的机型。留空则使用系统报告的型号。",
                        "對方在探測回應中讀到的機型。留空則使用系統回報的型號。",
                        "Model reported during discovery. Leave blank to use the system model.",
                        "検出応答で相手に伝える機種名です。空欄の場合はシステム報告の型番を使います。",
                        "검색 응답에서 상대방에게 전달되는 모델명입니다. 비워 두면 시스템 모델명을 사용합니다.");
            case "receive.media_capabilities":
                return L10n.tr(
                        "探测应答里告诉对端「我能原样存下什么」。留空用内置值（声明 HEVC 与 MP4 容器）。这一行会覆盖内置值：只要填了内容，对端看到的就是这里的内容，而不是内置的那份——填入一份不含 public.mpeg-4 的声明（例如照抄真机 iPhone 的原文），对端仍会转码。",
                        "探測回應中告知對方「可原樣接收的格式」。留空則使用內建值（宣告 HEVC 與 MP4 容器）。填寫後將覆蓋內建值：若不含 public.mpeg-4，對方仍可能轉碼。",
                        "Media formats advertised during discovery. Leave blank for the built-in value (HEVC + MP4). Any custom value overrides it completely.",
                        "検出応答で相手に伝える対応メディア形式。空欄時は内蔵値（HEVC / MP4 対応）を使用します。入力すると内蔵値を上書きします。",
                        "검색 응답에서 상대방에게 알리는 미디어 지원 형식입니다. 비워 두면 기본값(HEVC 및 MP4 지원)을 사용하며, 입력 시 기본값을 덮어씁니다.");
            case "receive.directory":
                return L10n.tr(
                        "留空按文件类型分目录保存；填写后全部放进该目录。",
                        "留空依檔案類型分資料夾儲存；填寫後全部存入該目錄。",
                        "Leave blank to sort files by type; set a path to save everything there.",
                        "空欄時はファイル種別ごとに振り分け保存します。指定するとすべてそのフォルダに保存します。",
                        "비워 두면 파일 유형별로 분류 저장하며, 경로를 지정하면 모두 해당 폴더에 저장합니다.");
            case "receive.byte_limit":
                return L10n.tr(
                        "一次投送最多写入多少字节，超出后拒绝该成员并继续读完这一次投送。",
                        "單次傳送最多寫入的位元組數，超出後將拒絕該項目並繼續完成其餘接收。",
                        "Maximum bytes accepted in one transfer; oversized entries are rejected.",
                        "1回の転送で書き込める最大バイト数。超過したファイルは拒否されます。",
                        "한 번의 전송에서 기록할 수 있는 최대 바이트 수입니다. 초과하는 파일은 거부됩니다.");
            case "receive.overwrite":
                return L10n.tr(
                        "接收目录里已有同名文件时直接覆盖，而不是加编号另存。",
                        "接收目錄已有同名檔案時直接覆寫，而非加上編號另存。",
                        "Overwrite files with the same name instead of appending a number.",
                        "保存先に同名ファイルがある場合、連番を付けずに上書きします。",
                        "저장 폴더에 같은 이름의 파일이 있으면 번호를 붙이지 않고 바로 덮어씁니다.");
            case "receive.follow_oshare":
                return L10n.tr(
                        "互传开着「所有人」时跟着接收；关掉此项改由本页按钮控制。",
                        "互傳開啟「所有人」時同步接收；關閉後改由本頁按鈕控制。",
                        "Automatically receive when O+Share is set to Everyone; disable to control manually here.",
                        "O+Share が「すべての人」のときに自動で受信します。オフにすると本アプリのボタンで制御します。",
                        "O+Share가 '모든 사람'으로 켜져 있을 때 자동으로 수신합니다. 끄면 앱 버튼으로 직접 제어합니다.");
            case "receive.decision_timeout_ms":
                return L10n.tr(
                        "邀请弹出后多久没人应答就当作拒绝。卡片和通知用同一个数。",
                        "邀請彈出後多久無人回應即視為拒絕。卡片與通知共用此設定。",
                        "How long an incoming invite waits before auto-declining (applies to cards and notifications).",
                        "受信確認が表示されてから応答がない場合に自動拒否するまでの時間。",
                        "수신 요청이 표시된 후 응답이 없을 때 자동 거절하기까지의 시간입니다.");
            case "server.read_timeout_ms":
                return L10n.tr(
                        "连接上多久没有任何数据就断开。大文件传输时不宜过短。",
                        "連線上多久沒有資料即中斷。大檔案傳輸時不宜設得過短。",
                        "Disconnect if no incoming data arrives within this time. Avoid setting too low for large files.",
                        "受信接続で無通信状態が続いた場合に切断する時間。大容量転送時は短くしすぎないでください。",
                        "수신 연결에서 데이터가 없을 때 연결을 끊는 시간입니다. 대용량 파일 전송 시 너무 짧게 설정하지 마세요.");
            case "server.handshake_timeout_ms":
                return L10n.tr(
                        "从连接建立起，等对端发出第一行请求的最长时间。",
                        "從連線建立起，等待對方送出第一行請求的最長時間。",
                        "Maximum wait for the peer's first request line after connecting.",
                        "接続確立後、相手から最初のリクエストが届くまでの待機上限。",
                        "연결 후 상대방의 첫 요청을 기다리는 최대 시간입니다.");
            case "client.connect_timeout_ms":
                return L10n.tr(
                        "点了一个设备之后，最多等多久让它接受连接。",
                        "點選裝置後，最多等待多久讓對方接受連線。",
                        "Maximum wait for a selected peer to accept the connection.",
                        "送信先デバイスを選択してから接続が確立するまでの待機上限。",
                        "기기를 선택한 후 연결이 수락될 때까지 기다리는 최대 시간입니다.");
            case "client.read_timeout_ms":
                return L10n.tr(
                        "发出一条请求之后，多久收不到任何回应就放弃。问一句 HTTP 本就是毫秒级的，等对方的人做决定是下面那一行。",
                        "送出請求後多久未收到回應即放棄。等待對方使用者點選接受請看下一項。",
                        "Timeout for normal HTTP responses. Waiting for the recipient to tap Accept is configured below.",
                        "通常のリクエスト応答を待つ上限時間。相手が承認をタップする待ち時間は下の項目です。",
                        "일반 요청 응답을 기다리는 시간입니다. 상대방이 수락을 누를 때까지의 대기는 아래 항목에서 설정합니다.");
            case "client.upload_read_timeout_ms":
                return L10n.tr(
                        "档案已经在发，等的是对面手机上那个人点「接受」。他犹豫多久都合法，所以它比上面那行长得多。",
                        "正在等候對方手機上的使用者點選「接受」，因此應比一般請求逾時長得多。",
                        "How long to wait for the recipient to tap Accept on their device.",
                        "相手の端末で「受け入れる」がタップされるのを待つ上限時間。",
                        "상대방 기기에서 '수락'을 누를 때까지 기다리는 최대 시간입니다.");
            case "http.response_limit":
                return L10n.tr(
                        "单个应答最多读取多少字节，防止对端用一段很长的正文撑满内存。",
                        "單一回應最多讀取的位元組數，防止過長內容耗盡記憶體。",
                        "Maximum bytes read from a single HTTP response to guard memory usage.",
                        "1つの HTTP レスポンスで読み込む最大バイト数（メモリ保護用）。",
                        "메모리 보호를 위해 단일 HTTP 응답에서 읽을 수 있는 최대 바이트 수입니다.");
            case "discovery.remembered_peers":
                return L10n.tr(
                        "换过名字之后还保留几个发布过的旧实例名，让仍记着它们的设备能找到本机。",
                        "更名後仍保留的舊實例名稱數量，讓已快取舊名稱的裝置仍能找到本機。",
                        "Number of previous instance names kept after renaming so cached peers can still find this device.",
                        "名前変更後に保持する旧インスタンス名の数。キャッシュ済みの相手から引き続き見つかります。",
                        "이름 변경 후에도 기존 캐시를 가진 기기가 찾을 수 있도록 유지할 이전 인스턴스 이름 개수입니다.");
            case "log.level":
                return L10n.tr(
                        "写进诊断日志的详细程度。debug 连过程中的细节一起记。",
                        "寫入診斷日誌的詳細程度。debug 會連過程細節一併記錄。",
                        "Verbosity of diagnostic logs. debug records full step-by-step details.",
                        "診断ログの詳細度。debug は処理の詳細も記録します。",
                        "진단 로그의 상세 수준입니다. debug는 세부 동작 과정까지 기록합니다.");
            default:
                return fallback;
        }
    }

    /** One catalog line into a row. Throws rather than skipping, so a bad table is loud. */
    private static Setting parse(String line) {
        String[] fields = line.split("\t", -1);
        if (fields.length != 5) {
            throw new IllegalStateException("a catalog line has five fields: " + line);
        }
        String key = fields[0];
        String spec = fields[1];
        String value = fields[2];
        String title = fields[3];
        String summary = fields[4];

        if (spec.equals("switch")) {
            return new Setting(key, Control.SWITCH, value, title, summary, "", 0, 0, 0,
                    new ArrayList<>());
        }
        String[] parts = spec.split(":", -1);
        if (parts[0].equals("number") && parts.length == 4) {
            return new Setting(key, Control.NUMBER, value, title, summary, unitName(parts[3]),
                    Long.parseLong(parts[1]), Long.parseLong(parts[2]), 0, new ArrayList<>());
        }
        if (parts[0].equals("choice") && parts.length == 2) {
            List<String> options = new ArrayList<>();
            Collections.addAll(options, parts[1].split("\\|", -1));
            return new Setting(key, Control.CHOICE, value, title, summary, "", 0, 0, 0, options);
        }
        if (parts[0].equals("text") && parts.length == 2) {
            return new Setting(key, Control.TEXT, value, title, summary, "", 0, 0,
                    Integer.parseInt(parts[1]), new ArrayList<>());
        }
        throw new IllegalStateException("unknown kind spec for " + key + ": " + spec);
    }

    private static String unitName(String spec) {
        switch (spec) {
            case "bytes":
            case "ms":
                return spec;
            case "plain":
                return "";
            default:
                throw new IllegalStateException("unknown unit: " + spec);
        }
    }

    private static String localizedUnit(String unitKind) {
        switch (unitKind) {
            case "bytes":
                return L10n.tr("字节", "位元組", "bytes", "バイト", "바이트");
            case "ms":
                return L10n.tr("毫秒", "毫秒", "ms", "ミリ秒", "ms");
            default:
                return "";
        }
    }

    private static boolean isSwitchValue(String value) {
        return value.equals("true") || value.equals("false");
    }

    /** A byte count in the largest binary unit that keeps it readable. */
    static String size(long bytes) {
        long[] steps = {1L << 40, 1L << 30, 1L << 20, 1L << 10};
        String[] names = {"TiB", "GiB", "MiB", "KiB"};
        for (int index = 0; index < steps.length; index++) {
            if (Math.abs(bytes) >= steps[index]) {
                return tidy((double) bytes / steps[index], names[index]);
            }
        }
        return bytes + " B";
    }

    /**
     * A span of milliseconds in seconds or minutes when it divides evenly.
     *
     * <p>Only when it divides evenly: "1.5 秒" next to a field that stores 1500 reads like
     * the field holds 1.5, and the person then edits it to 1.5 and is refused.
     */
    static String duration(long milliseconds) {
        if (milliseconds != 0 && milliseconds % 60_000 == 0) {
            long mins = milliseconds / 60_000;
            return L10n.fmt("%d 分钟", "%d 分鐘", "%d min", "%d 分", "%d분", mins);
        }
        if (milliseconds != 0 && milliseconds % 1_000 == 0) {
            long secs = milliseconds / 1_000;
            return L10n.fmt("%d 秒", "%d 秒", "%d s", "%d 秒", "%d초", secs);
        }
        return L10n.fmt("%d 毫秒", "%d 毫秒", "%d ms", "%d ミリ秒", "%d ms", milliseconds);
    }

    /** A quotient as "8" or "1.5", with no trailing ".0". */
    private static String tidy(double value, String name) {
        if (value == Math.rint(value)) {
            return (long) value + " " + name;
        }
        return String.format(java.util.Locale.ROOT, "%.1f %s", value, name);
    }

    private static List<String> linesOf(String text) {
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static Map<String, String> valuesOf(String text) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : linesOf(text)) {
            int at = line.indexOf('=');
            if (!line.startsWith("#") && at > 0) {
                values.put(line.substring(0, at), line.substring(at + 1));
            }
        }
        return values;
    }
}
