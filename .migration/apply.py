import pathlib, re, sys
root = pathlib.Path('.')
def read(p): return (root/p).read_text(encoding='utf-8')
def write(p,s): (root/p).write_text(s,encoding='utf-8')
def sub(p, old, new, cnt=1):
    s=read(p)
    if old not in s:
        print('MISS',p,old[:80]); return
    write(p,s.replace(old,new,cnt)); print('ok',p,old[:50])

# ---- app/build.gradle 身份/版本/签名/32+64合一
p='app/build.gradle'; s=read(p)
s=s.replace("def keystorePath = providers.gradleProperty('feiplayKeystore').getOrElse('')",
 "def keystorePath = providers.gradleProperty('feiplayKeystore').getOrElse(System.getenv('RELEASE_KEYSTORE_PATH') ?: '')")
s=s.replace("def storePass = System.getenv('FEIPLAY_STORE_PASSWORD') ?: ''",
 "def storePass = System.getenv('FEIPLAY_STORE_PASSWORD') ?: (System.getenv('RELEASE_STORE_PASSWORD') ?: '')")
s=s.replace("def keyPass = System.getenv('FEIPLAY_KEY_PASSWORD') ?: storePass",
 "def keyPass = System.getenv('FEIPLAY_KEY_PASSWORD') ?: (System.getenv('RELEASE_KEY_PASSWORD') ?: storePass)")
s=s.replace("def keyAliasName = System.getenv('FEIPLAY_KEY_ALIAS') ?: 'androiddebugkey'",
 "def keyAliasName = System.getenv('FEIPLAY_KEY_ALIAS') ?: (System.getenv('RELEASE_KEY_ALIAS') ?: 'androiddebugkey')")
s=s.replace("""// 64/32 单独出包不混包：默认 64 位，32 位包传 -PfeiplayAbi=armeabi-v7a
def feiplayAbi = providers.gradleProperty('feiplayAbi').getOrElse('arm64-v8a')
if (!(feiplayAbi in ['arm64-v8a', 'armeabi-v7a']))
    throw new GradleException('feiplayAbi 只认 arm64-v8a / armeabi-v7a，收到：' + feiplayAbi)
def otherAbi = feiplayAbi == 'arm64-v8a' ? 'armeabi-v7a' : 'arm64-v8a'""",
 """// 影视车 TV：32+64 合一包，在线更新只发一包不用选架构
def feiplayAbi = 'arm64-v8a'
def otherAbi = 'armeabi-v7a'""")
s=s.replace("applicationId 'com.feiplay.tv.native'","applicationId 'com.yingshiche.mobile.tv'")
s=s.replace("versionCode 1006015","versionCode 1007004")
s=s.replace("versionName '1.6.6'","versionName '1.7.4'")
s=s.replace("ndk { abiFilters feiplayAbi }","ndk { abiFilters 'armeabi-v7a', 'arm64-v8a' }")
s=s.replace("""        // 单架构包剥掉另一架构的库与 Chaquopy 资产（64/32 不混包）
        exclude "lib/${otherAbi}/**"
        exclude 'assets/nodejs/**'
        exclude "assets/chaquopy/*${otherAbi}*"
        exclude "assets/chaquopy/bootstrap-native/${otherAbi}/**\"""",
 """        exclude 'assets/nodejs/**'""")
# mergeAssets 删另一架构逻辑去掉，只删 nodejs
s=re.sub(r"// 单架构包剥另一架构 Chaquopy 资产.*?tasks\.matching.*?doLast \{.*?\n        \}\n\}",
"""// 32+64 合一包：Chaquopy 双架构资产都留，只删 nodejs 资产
tasks.matching { it.name.startsWith('merge') && it.name.endsWith('Assets') }
        .configureEach {
            outputs.upToDateWhen { false }
            doLast {
                outputs.files.each { dir ->
                    if (!dir.isDirectory()) return
                    def nodejs = new File(dir, 'nodejs')
                    if (nodejs.exists()) nodejs.deleteDir()
                }
            }
        }""", s, flags=re.S)
write(p,s); print('build.gradle done')

# ---- AndroidManifest
p='app/src/main/AndroidManifest.xml'; s=read(p)
s=s.replace('android:label="FeiPlay"','android:label="影视车"')
s=s.replace("""    <uses-feature android:name="android.software.leanback" android:required="false" />""",
"""    <uses-feature android:name="android.software.leanback" android:required="false" />
    <queries>
        <intent>
            <action android:name="android.speech.action.RECOGNIZE_SPEECH" />
        </intent>
    </queries>""")
# MainActivity 去 launcher，Splash 接 launcher
s=s.replace("""        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
                <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
            </intent-filter>
        </activity>""",
"""        <activity
            android:name=".YscSplashActivity"
            android:exported="true"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
                <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
            </intent-filter>
        </activity>
        <activity
            android:name=".MainActivity"
            android:exported="false"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden" />
        <activity
            android:name=".YscQrActivity"
            android:exported="false"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden" />
        <activity
            android:name=".YscSponsorsActivity"
            android:exported="false"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden" />
        <activity
            android:name=".YscAudioActivity"
            android:exported="false"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden" />""")
write(p,s); print('manifest done')

base='app/src/main/java/com/feiplay/nativeui/'
# ---- Ui 字标
sub(base+'Ui.java','feiW = paint.measureText("Fei");','feiW = paint.measureText("影视");')
sub(base+'Ui.java','canvas.drawText("Fei", 0, baseline, paint);','canvas.drawText("影视", 0, baseline, paint);')
sub(base+'Ui.java','canvas.drawText("Play", feiW, baseline, paint);','canvas.drawText("车", feiW, baseline, paint);')
# ---- MainActivity 顶栏听书+天气
sub(base+'MainActivity.java','String[] names = {"首页", "直播", "短剧", "搜索", "收藏", "历史", "推荐", "设置"};',
    'String[] names = {"首页", "直播", "短剧", "搜索", "收藏", "历史", "听书", "推荐", "设置"};')
sub(base+'MainActivity.java','''            case "推荐":''','''            case "听书":
                startActivity(new Intent(this, YscAudioActivity.class));
                break;
            case "推荐":''')
sub(base+'MainActivity.java','clockDate.setText(new java.text.SimpleDateFormat("M月d日 EEEE", java.util.Locale.CHINA).format(now));',
    '''String yscWeather = YscWeather.text();
        clockDate.setText(new java.text.SimpleDateFormat("M月d日 EEEE", java.util.Locale.CHINA).format(now)
                + (yscWeather.isEmpty() ? "" : " " + yscWeather));''')
# ---- SearchActivity 语音搜索
sub(base+'SearchActivity.java','''        Button searchBtn = Ui.capsule(this, "搜索");''',
'''        Button voiceBtn = Ui.capsule(this, "语音搜索");
        voiceBtn.setOnClickListener(v -> startVoiceSearch());
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        voiceLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(voiceBtn, voiceLp);
        topBtns.add(voiceBtn);
        Button searchBtn = Ui.capsule(this, "搜索");''')
s=read(base+'SearchActivity.java')
anchor='    private void doSearch(String wordRaw) {'
voice='''
    private static final int REQ_VOICE_SEARCH = 7301;

    /** 语音搜索：调系统语音识别（中文），说片名自动搜索；电视没装识别提示键盘/扫码。 */
    private void startVoiceSearch() {
        try {
            android.content.Intent intent = new android.content.Intent(
                    android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "说片名");
            startActivityForResult(intent, REQ_VOICE_SEARCH);
        } catch (Throwable t) {
            android.widget.Toast.makeText(this,
                    "这台电视没装语音识别，用字母键盘或手机扫码输入",
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_VOICE_SEARCH || res != RESULT_OK || data == null) return;
        java.util.ArrayList<String> results = data.getStringArrayListExtra(
                android.speech.RecognizerIntent.EXTRA_RESULTS);
        if (results != null && !results.isEmpty() && !results.get(0).trim().isEmpty()) {
            doSearch(results.get(0).trim());
        }
    }

'''
if anchor in s and 'REQ_VOICE_SEARCH' not in s:
    write(base+'SearchActivity.java', s.replace(anchor, voice+anchor,1)); print('voice ok')
# ---- SettingsActivity 入口
sub(base+'SettingsActivity.java','{"源与内容", "接口配置", "直播配置", "短剧源归类", "TMDB 配置"},',
    '{"源与内容", "接口配置", "直播配置", "短剧源归类", "听书", "TMDB 配置"},')
sub(base+'SettingsActivity.java','{"推荐与同步", "追剧推荐", "追更与剧评", "备份与同步"},',
    '{"推荐与同步", "追剧推荐", "追更与剧评", "备份与同步", "扫码同步/推送"},')
sub(base+'SettingsActivity.java','{"系统", "存储与缓存", "日志与诊断", "更新日志", "关于 FeiPlay"},',
    '{"系统", "存储与缓存", "日志与诊断", "更新日志", "赞助荣誉墙", "关于 FeiPlay"},')
sub(base+'SettingsActivity.java','if ("关于 FeiPlay".equals(name)) return "关于";',
    'if ("关于 FeiPlay".equals(name)) return "关于影视车";')
sub(base+'SettingsActivity.java','''            case "更新日志": detailDesc.setText("当前版本更新内容。"); rows = changelogRows(); break;''',
'''            case "更新日志": detailDesc.setText("当前版本更新内容。"); rows = changelogRows(); break;
            case "扫码同步/推送": detailDesc.setText("手机扫码同步密钥、推送接口/直播/视频、弹幕地址与登录账号。"); rows = yscQrRows(); break;
            case "赞助荣誉墙": detailDesc.setText("感谢赞助的朋友，名单与官网同步。"); rows = yscSponsorRows(); break;
            case "听书": detailDesc.setText("当前接口的听书源，选中进首页收听。"); rows = yscAudioRows(); break;''')
s=read(base+'SettingsActivity.java')
anchor='    private List<Row> changelogRows() {'
extra='''
    private List<Row> yscQrRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("同步密钥", "TMDB / MDBList / Trakt ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "keys"))));
        rows.add(new Row("扫码推送", "接口 / 直播 / 视频 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "push"))));
        rows.add(new Row("壳子弹幕地址", "扫码输入 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "danmaku_shell"))));
        rows.add(new Row("LogVar地址", "扫码输入 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "danmaku_logvar"))));
        rows.add(new Row("登录同步", "账号密码扫码同步，imei 自己填 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "login"))));
        return rows;
    }

    private List<Row> yscSponsorRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("赞助荣誉墙", "查看名单 ›",
                () -> startActivity(new android.content.Intent(this, YscSponsorsActivity.class))));
        return rows;
    }

    private List<Row> yscAudioRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("听书源", "选源收听 ›",
                () -> startActivity(new android.content.Intent(this, YscAudioActivity.class))));
        return rows;
    }

'''
if anchor in s and 'yscQrRows' not in s.split(anchor)[0][-2000:]:
    # yscQrRows 已在 switch 引用，定义不存在才加
    if 'private List<Row> yscQrRows()' not in s:
        write(base+'SettingsActivity.java', s.replace(anchor, extra+anchor,1)); print('settings rows ok')
# 更新日志内容
s=read(base+'SettingsActivity.java')
s=re.sub(r'String\[\] items = \{.*?\};', '''String[] items = {
                "TV 界面换原生大屏，顶栏首页/直播/短剧/搜索/收藏/历史/听书/设置",
                "搜索左键盘右热搜，新增语音搜索",
                "详情左播右简介底选集，设置左菜单右详情",
                "扫码同步/推送、弹幕扫码、登录同步保留",
                "听书、赞助荣誉墙保留，顶栏日期星期天气",
                "启动视频与首次部署页，32+64 合一包",
        };''', s, count=1, flags=re.S)
s=s.replace('rows.add(new Row("FeiPlay", "面向电视的媒体播放器 · 基于 Koreplay 二次开发", null));',
            'rows.add(new Row("影视车", "面向电视的媒体播放器 · 基于 Koreplay / FeiPlay-TV 二次开发", null));')
write(base+'SettingsActivity.java',s); print('settings changelog/about ok')
# ---- AppUpdater 指向 yingshiche-tv
p=base+'AppUpdater.java'; s=read(p)
s=s.replace('https://api.github.com/repos/wentuo121/FeiPlay-TV/releases/latest',
            'https://api.github.com/repos/zhaozhang568-dotcom/yingshiche-tv/releases/latest')
s=s.replace('''                rel.version = normalizeVersion(json.optString("tag_name", ""));
                if (rel.version.isEmpty()) throw new Exception("发布标签不是版本号");''',
'''                rel.version = normalizeVersion(json.optString("tag_name", ""));
                if (rel.version.isEmpty()) {
                    java.util.regex.Matcher vm = java.util.regex.Pattern
                            .compile("版本\\\\s*([0-9]+\\\\.[0-9]+\\\\.[0-9]+)")
                            .matcher(json.optString("body", ""));
                    if (vm.find()) rel.version = vm.group(1);
                }
                if (rel.version.isEmpty()) throw new Exception("发布标签不是版本号");''')
s=s.replace('if (name.startsWith("FeiPlay")) { chosen = a; break; }',
            'if (name.startsWith("yingshiche-tv")) { chosen = a; break; }')
s=s.replace('return n.contains("双架构") || n.contains("universal");',
            'return n.contains("双架构") || n.contains("universal") || n.contains("yingshiche-tv-release");')
s=s.replace('"FeiPlay-TV" + rel.version','"yingshiche-tv-" + rel.version')
s=s.replace('"FeiPlay-v" + rel.version','"yingshiche-tv-v" + rel.version')
s=s.replace('系统不让 FeiPlay 直接装更新','系统不让影视车直接装更新')
s=s.replace('给 FeiPlay 开安装权限','给影视车开安装权限')
write(p,s); print('updater ok')
# ---- QrPushServer 品牌
sub(base+'QrPushServer.java','<div class=logo>Fei<b>Play</b></div>','<div class=logo>影视<b>车</b></div>')
# ---- NativeApp 崩溃日志品牌
sub(base+'NativeApp.java','FeiPlay 原生版崩溃日志','影视车 TV 崩溃日志')
print('apply done')

# ---- DanmakuApi 降级链：壳子(danmaku_shell_base/DANMU_API) > 接口 > LogVar列表第一，失败/空依次试
p='core/src/main/java/com/github/tvbox/osc/api/DanmakuApi.java'; s=read(p)
old_getapi = '''    private static String getApiUrl() {
        String custom = Hawk.get(HawkConfig.DANMU_API, "");
        if (!TextUtils.isEmpty(custom) && !TextUtils.isEmpty(custom.trim()))
            return custom.trim();
        String config = ApiConfig.get().getDanmaku().trim();
        if (!TextUtils.isEmpty(config)) return config;'''
new_getapi = '''    /** 弹幕降级链候选：壳子地址 > 接口自带 > LogVar 列表第一个，去重保序。 */
    private static java.util.List<String> candidateApiUrls() {
        java.util.List<String> out = new ArrayList<>();
        String shell = Hawk.get("danmaku_shell_base", "");
        if (shell != null && !shell.trim().isEmpty()) out.add(shell.trim());
        String custom = Hawk.get(HawkConfig.DANMU_API, "");
        if (custom != null && !custom.trim().isEmpty() && !out.contains(custom.trim()))
            out.add(custom.trim());
        try {
            String config = ApiConfig.get().getDanmaku().trim();
            if (!config.isEmpty() && !out.contains(config)) out.add(config);
        } catch (Throwable ignored) {}
        try {
            String raw = Hawk.get("mobile_logvar_sources", "");
            if (!TextUtils.isEmpty(raw)) {
                JSONArray sources = new JSONArray(raw);
                for (int i = 0; i < sources.length(); i++) {
                    JSONObject item = sources.optJSONObject(i);
                    String url = item == null ? "" : item.optString("url", "").trim();
                    if (!url.isEmpty()) {
                        if (!out.contains(url)) out.add(url);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static String getApiUrl() {
        java.util.List<String> candidates = candidateApiUrls();
        return candidates.isEmpty() ? "" : candidates.get(0);
    }

    private static String getApiUrlLegacy() {
        String custom = Hawk.get(HawkConfig.DANMU_API, "");
        if (!TextUtils.isEmpty(custom) && !TextUtils.isEmpty(custom.trim()))
            return custom.trim();
        String config = ApiConfig.get().getDanmaku().trim();
        if (!TextUtils.isEmpty(config)) return config;'''
if old_getapi in s:
    s=s.replace(old_getapi,new_getapi,1); print('danmaku candidates ok')
else:
    print('MISS danmaku getApiUrl')
# search 入口改候选迭代：原 search 改名 searchOne，新增 search 包装
s=s.replace('    public static void search(String name, String episode, SearchCallback callback) {',
'''    public static void search(String name, String episode, SearchCallback callback) {
        java.util.List<String> candidates = candidateApiUrls();
        if (candidates.isEmpty() || callback == null) {
            if (callback != null) callback.onNotFound();
            return;
        }
        searchCandidate(name, episode, callback, candidates, 0);
    }

    private static void searchCandidate(String name, String episode,
                                        SearchCallback callback,
                                        java.util.List<String> candidates, int index) {
        if (index >= candidates.size()) {
            callback.onNotFound();
            return;
        }
        searchOne(candidates.get(index), name, episode, new SearchCallback() {
            @Override public void onFound(String url) { callback.onFound(url); }
            @Override public void onFound(String url, String a, String e) {
                callback.onFound(url, a, e);
            }
            @Override public void onNotFound() {
                searchCandidate(name, episode, callback, candidates, index + 1);
            }
            @Override public void onNotFound(String reason) {
                if (index + 1 < candidates.size())
                    searchCandidate(name, episode, callback, candidates, index + 1);
                else callback.onNotFound(reason);
            }
        });
    }

    private static void searchOne(String apiUrl, String name, String episode,
                                  SearchCallback callback) {''',1)
s=s.replace('''    private static void searchOne(String apiUrl, String name, String episode,
                                  SearchCallback callback) {
        String apiUrl = getApiUrl();''',
'''    private static void searchOne(String apiUrl, String name, String episode,
                                  SearchCallback callback) {''',1)
write(p,s); print('danmaku fallback ok')

# ===== 哥哥追加：Node/嗅探/IJK/Trakt双向打通，下载砍掉 =====
# IJK：去掉 libijk 排除，保留 libnode/node_bridge 进包
p='app/build.gradle'; s=read(p)
s=s.replace("'lib/*/libstat.so', 'lib/*/libijkffmpeg.so', 'lib/*/libijksdl.so']","'lib/*/libstat.so']")
s=s.replace("'lib/*/libxl_stat.so', 'lib/*/libijkffmpeg.so', 'lib/*/libijksdl.so']","'lib/*/libxl_stat.so']")
s=s.replace("""            excludes += ['lib/*/libnode.so', 'lib/*/libnode_bridge.so',
                         'lib/*/libplayer.so']""",
"""            excludes += ['lib/*/libplayer.so']""")
# Kotlin + Node native bridge + coroutines
if 'kotlin-android' not in s and 'org.jetbrains.kotlin.android' not in s:
    s=s.replace("apply plugin: 'com.android.application'",
"apply plugin: 'com.android.application'\napply plugin: 'org.jetbrains.kotlin.android'",1)
if 'externalNativeBuild' not in s:
    s=s.replace("    compileOptions {",
"""    externalNativeBuild {
        cmake {
            path file('src/main/cpp/CMakeLists.txt')
        }
    }
    defaultConfig {
        externalNativeBuild {
            cmake {
                cppFlags '-std=c++17'
                arguments '-DANDROID_STL=c++_shared'
            }
        }
    }
    compileOptions {""",1)
if 'kotlinx-coroutines-android' not in s:
    s=s.replace("implementation 'com.google.zxing:core:3.3.0'",
"implementation 'com.google.zxing:core:3.3.0'\n    implementation 'org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2'\n    implementation 'org.jetbrains.kotlin:kotlin-stdlib:2.4.21'",1)
write(p,s); print('ijk/node build ok')
# Manifest 注册 IJK 页
p='app/src/main/AndroidManifest.xml'; s=read(p)
if 'YscIjkActivity' not in s:
    s=s.replace('</application>', '''        <activity
            android:name=".YscIjkActivity"
            android:exported="false"
            android:screenOrientation="landscape"
            android:configChanges="orientation|screenSize|keyboardHidden" />
    </application>''',1)
    write(p,s); print('ijk manifest ok')
base='app/src/main/java/com/feiplay/nativeui/'
# 详情起播 IJK 分流
sub(base+'DetailActivity.java',
'''    private void startPlayback(String url, Map<String, String> headers,
                               Movie.Video.UrlBean.UrlInfo.InfoBean ep, String cacheKey) {''',
'''    private void startPlayback(String url, Map<String, String> headers,
                               Movie.Video.UrlBean.UrlInfo.InfoBean ep, String cacheKey) {
        if ("ijk".equals(Prefs.str("ysc_player_kernel", "exo"))) {
            try {
                org.json.JSONObject hj = new org.json.JSONObject();
                if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                    if (e.getKey() != null && e.getValue() != null) hj.put(e.getKey(), e.getValue());
                startActivity(new android.content.Intent(this, YscIjkActivity.class)
                        .putExtra("url", url)
                        .putExtra("title", ep == null ? "" : ep.name)
                        .putExtra("headers", hj.toString()));
                saveHistory();
                return;
            } catch (Throwable ignored) {}
        }''')
# 直播起播 IJK 分流
sub(base+'LiveActivity.java','    private boolean startMedia(String url, Map<String, String> headers, String format) {',
'''    private boolean startMedia(String url, Map<String, String> headers, String format) {
        if ("ijk".equals(Prefs.str("ysc_player_kernel", "exo"))) {
            try {
                org.json.JSONObject hj = new org.json.JSONObject();
                if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                    if (e.getKey() != null && e.getValue() != null) hj.put(e.getKey(), e.getValue());
                startActivity(new android.content.Intent(this, YscIjkActivity.class)
                        .putExtra("url", url)
                        .putExtra("title", "直播")
                        .putExtra("headers", hj.toString()));
                return true;
            } catch (Throwable ignored) {}
        }''')
# 设置：播放内核行 + Trakt 双向 + 说明改
p=base+'SettingsActivity.java'; s=read(p)
s=s.replace('''    private List<Row> playbackRows() {
        List<Row> rows = new ArrayList<>();''',
'''    private List<Row> playbackRows() {
        List<Row> rows = new ArrayList<>();
        boolean ijkKernel = "ijk".equals(Prefs.str("ysc_player_kernel", "exo"));
        rows.add(new Row("播放内核", ijkKernel ? "IJK ›" : "EXO ›", () ->
                showChoice("播放内核", new String[]{"EXO", "IJK"}, ijkKernel ? 1 : 0, pick -> {
                    Hawk.put("ysc_player_kernel", pick == 1 ? "ijk" : "exo");
                    backToRightList();
                })));''',1)
s=s.replace('"目前只登录并统计待看数量：不会把 Trakt 追更/进度同步到本机，"',
            '"双向同步：Trakt 待看/历史/进度拉到本机，本机收藏/历史推到 Trakt。"')
s=s.replace('"目前只登录并统计待看数量，不落本机追更/进度，也不上传本机记录。"',
            '"双向同步待看/历史/进度；本机收藏推待看、历史推观看记录。"')
s=s.replace('rows.add(new Row("同步待看数量",','rows.add(new Row("双向同步",')
# syncTraktNow 换双向实现（保留方法名与状态回显）
s=re.sub(r'    private void syncTraktNow\(\) \{.*?\n    \}\n\n    private void disconnectTrakt\(\)',
'''    private void syncTraktNow() {
        JSONObject tokens = traktTokens();
        if (tokens == null) { setStatus("还没连接 Trakt。"); return; }
        if (traktSyncing) { setStatus("正在同步 Trakt，等结果出来。"); return; }
        traktSyncing = true;
        setStatus("正在双向同步 Trakt…");
        new Thread(() -> {
            String msg;
            try {
                msg = YscTraktSync.sync();
            } catch (Throwable e) {
                msg = e.getMessage() == null ? "同步失败" : e.getMessage();
            }
            traktSyncing = false;
            String m = msg;
            main.post(() -> finishAsyncPane("追更与剧评", m));
        }, "trakt-sync").start();
    }

    private void disconnectTrakt()''', s, count=1, flags=re.S)
write(p,s); print('settings kernel/trakt ok')
# NativeApp 注入 Node 工厂
p=base+'NativeApp.java'; s=read(p)
if 'NodeSpiderRegistry' not in s:
    s=s.replace('''    @Override
    protected void onClientCreate() {''',
'''    @Override
    protected void onClientCreate() {
        try {
            com.github.tvbox.osc.api.ApiConfig.get().setNodeSpiderFactory(source ->
                    new com.github.tvbox.osc.mobile.node.NodeSpider(
                            source.getKey(), source.getApi(), source.getType(),
                            com.orhanobut.hawk.Hawk.get(
                                    com.github.tvbox.osc.util.HawkConfig.API_URL, "")));
        } catch (Throwable ignored) {}''',1)
    write(p,s); print('node factory ok')

# Node：core ApiConfig 工厂/applyNodeConfig/loadConfig 分流
p='core/src/main/java/com/github/tvbox/osc/api/ApiConfig.java'; s=read(p)
if 'applyNodeConfig' not in s:
    s=s.replace('''        if (isNodeConfigUrl(apiUrl)) {
            callback.error("不支持猫源接口，请换普通接口");
            return;
        }''',
'''        if (isNodeConfigUrl(apiUrl)) {
            final Activity act = activity;
            new Thread(() -> {
                try {
                    android.content.Context ctx = act != null ? act
                            : com.github.tvbox.osc.base.App.getInstance();
                    Class<?> bridge = Class.forName(
                            "com.github.tvbox.osc.mobile.node.YscNodeBridge");
                    bridge.getMethod("loadBlocking", android.content.Context.class,
                            String.class).invoke(null, ctx, apiUrl);
                    callback.success();
                } catch (Throwable th) {
                    Throwable cause = th.getCause() != null ? th.getCause() : th;
                    callback.error("Node 接口加载失败：" + cause.getMessage());
                }
            }, "ysc-node-load").start();
            return;
        }''',1)
    s=s.replace('''        if (isNodeConfigUrl(apiUrl)) {
            callback.error("不支持猫源接口，请换普通直播接口");
            return;
        }''','''        // Node 接口的直播由 Node 配置合并，直播单独加载不拦截''',1)
    # getCSP Node 优先
    s=s.replace('''    public Spider getCSP(SourceBean sourceBean) {''',
'''    public Spider getCSP(SourceBean sourceBean) {
        if (nodeSpiderFactory != null && isNodeJsSource(sourceBean)) {
            currentPyKey = "";
            return nodeSpiderFactory.create(sourceBean);
        }''',1)
    node_block = '''
    public static boolean isNodeJsSource(SourceBean sourceBean) {
        String api = sourceBean == null ? "" : sourceBean.getApi();
        return api.startsWith("/spider/") && !api.contains("://");
    }

    public interface NodeSpiderFactory {
        Spider create(SourceBean sourceBean);
    }

    private volatile NodeSpiderFactory nodeSpiderFactory;

    public void setNodeSpiderFactory(NodeSpiderFactory factory) {
        this.nodeSpiderFactory = factory;
    }

    /** 应用 Node 服务 /config：video/read/comic/music/pan 五组合并替换站点。 */
    public int applyNodeConfig(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("node 配置为空");
        }
        com.google.gson.JsonObject root = com.google.gson.JsonParser
                .parseString(json).getAsJsonObject();
        com.google.gson.JsonObject video = root.has("video")
                && root.get("video").isJsonObject()
                ? root.getAsJsonObject("video") : root;
        java.util.LinkedHashMap<String, com.google.gson.JsonElement> merged =
                new java.util.LinkedHashMap<>();
        appendNodeSites(merged, video.get("sites"));
        appendNodeSites(merged, groupSites(root, "read"));
        appendNodeSites(merged, groupSites(root, "comic"));
        appendNodeSites(merged, groupSites(root, "music"));
        appendNodeSites(merged, groupSites(root, "pan"));
        if (merged.isEmpty()) throw new IllegalStateException("接口返回 0 个站点");
        com.google.gson.JsonArray sites = new com.google.gson.JsonArray();
        for (com.google.gson.JsonElement element : merged.values()) sites.add(element);
        com.google.gson.JsonObject normalized = new com.google.gson.JsonObject();
        normalized.add("sites", sites);
        for (String key : new String[]{"parses", "flags", "logo", "spider",
                "wallpaper", "danmaku", "rules", "ads"}) {
            if (root.has(key)) normalized.add(key, root.get(key));
        }
        synchronized (this) {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearRuntimeCache();
            String selected = Hawk.get(HawkConfig.HOME_API, "");
            resetConfigData();
            parseJson("node://local", normalized.toString());
            String selectedKey = selected.startsWith("nodejs_")
                    ? selected.substring(7) : selected;
            for (SourceBean source : sourceBeanList.values()) {
                String key = source.getKey();
                if (!selectedKey.isEmpty() && selectedKey.equals(
                        key.startsWith("nodejs_") ? key.substring(7) : key)) {
                    setSourceBean(source);
                    break;
                }
            }
            if (sourceBeanList.isEmpty())
                throw new IllegalStateException("接口站点配置不完整");
            return sourceBeanList.size();
        }
    }

    private static com.google.gson.JsonElement groupSites(
            com.google.gson.JsonObject root, String group) {
        if (!root.has(group) || !root.get(group).isJsonObject()) return null;
        return root.getAsJsonObject(group).get("sites");
    }

    private static void appendNodeSites(
            java.util.LinkedHashMap<String, com.google.gson.JsonElement> target,
            com.google.gson.JsonElement sites) {
        if (sites == null || !sites.isJsonArray()) return;
        for (com.google.gson.JsonElement element : sites.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            com.google.gson.JsonObject obj = element.getAsJsonObject();
            String key = obj.has("key") && obj.get("key").isJsonPrimitive()
                    ? obj.get("key").getAsString().trim() : "";
            if (key.isEmpty() || !obj.has("type") || !obj.has("api")) continue;
            if (!obj.get("type").isJsonPrimitive()
                    || !obj.get("api").isJsonPrimitive()) continue;
            target.put(key, obj);
        }
    }

    public void clearNodeSites() {
        synchronized (this) {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearRuntimeCache();
            sourceBeanList.values().removeIf(ApiConfig::isNodeJsSource);
            if (isNodeJsSource(mHomeSource)) mHomeSource = null;
        }
    }

'''
    anchor='    public static boolean isNodeConfigUrl(String url) {'
    s=s.replace(anchor, node_block+anchor,1)
    write(p,s); print('node apiconfig ok')
# README/更新日志四项口径
p='README.md'
write(p, '''# 影视车 TV

影视车电视端，独立仓库，与手机端更新不同步，只有扫码打通。

- 包名 `com.yingshiche.mobile.tv`，版本 1.7.4 起小步提
- 32+64 合一包，在线更新指向本仓 Releases（update-target: tv）
- 界面底子：[FeiPlay-TV](https://github.com/wentuo121/FeiPlay-TV) `feiplay-tv` 分支原生大屏界面（哥哥已同意复制加工），上游 [Koreplay](https://github.com/ingriddaleusag-dotcom/Koreplay)
- 添加保留：扫码同步/推送、听书、赞助荣誉墙、弹幕扫码与降级链、登录同步、启动视频/首次部署、顶栏日期星期天气、语音搜索
- 打通：Node 接口（index.js.md5）、网页嗅探（type0）、IJK 内核、Trakt 双向同步
- 砍掉：下载（TV 没用，不做下载入口）

## 协议

GNU Affero General Public License v3.0，全文见 [LICENSE](LICENSE)，
版权与第三方来源见 [NOTICE](NOTICE)。本仓公开提供完整对应源码，
二次开发修改已在提交历史与更新日志中标注。
''')
print('readme ok')
