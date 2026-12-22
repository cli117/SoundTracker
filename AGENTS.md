# SoundTracker 项目级 Agent 协作与工程规范 (AGENTS.md)

本文档为 **SoundTracker**（`com.soundtracker.app`）仓库的常驻上下文交接与工程准则。新对话中的 Agent 进入仓库后应自动遵守本规范，无需重新摸索工具链、架构边界或重复踩坑。

---

## 一、项目定位、技术基线与协作铁律

1. **产品定位**：
   - **SoundTracker** 是一款 **100% 纯客户端离线运行** 的 Android 专业音频工作站与乐器打谱应用（无任何后端服务或云端上传）。
   - 核心四大能力域：**单曲 AI 伴奏提取 / 实时移调变速 / 母带防破音放大**、**乐器打谱与印刷级矢量五线谱工坊（含 SF2 真实采样合成）**、**1~10 轨切片混剪编曲台（含可调淡化与多工程管理）**、**微信直享与 GitHub Release 二进制增量差分更新（`.stpatch`）**。
   - 全面适配 **Android 手机（竖屏/横屏）、折叠屏与 Android 平板（横屏/竖屏）**。
2. **技术栈基线**：
   - **Android / Kotlin**：`AGP 8.7.3`、`Kotlin 2.0.21`（Compose Compiler Plugin）、`compileSdk = 35`、`targetSdk = 35`、`minSdk = 26`、`Java 17`。
   - **UI 与音频框架**：Jetpack Compose（`compose-bom:2024.10.01` + Material3 + `material-icons-extended`）、Media3 `ExoPlayer 1.5.0`、WorkManager `2.10.0`。
   - **Native C++17 / NDK**：`NDK 27.2.12479018`、`CMake 3.22.1`、目标 ABI 仅 `arm64-v8a` 与 `armeabi-v7a`；核心三方库含预编译 `ONNX Runtime`、`Rubber Band v4.0.0`（静态库）、`libmp3lame`（静态库）、`signalsmith-linear`（FFT）、`TinySoundFont`（`tsf.h`）。
3. **执行与交付铁律**：
   - **保护未入库本地大体积资产（严禁 `git clean -fdx`）**：仓库根目录下的 `.tools/`（本地 JDK 17 与 Android NDK）、`app/src/main/assets/models/*.onnx`（AI 分离模型权重，~186 MB）、`app/src/main/assets/soundfonts/grand_piano.sf2`（Salamander Grand Piano v3 Yamaha C5 无损 8 力度层真立体声三角钢琴，~327 MB）、`app/src/main/assets/soundfonts/studio_instruments.sf2`（定制 `GeneralUser GS` 其余 11 种采样音色库，~5.6 MB）及 `app/src/main/jniLibs/*/libonnxruntime.so`（~36 MB）因体积庞大已列入 `.gitignore`。**严禁删除、移动或执行会清理 ignored 文件的命令**（全新 `git clone` 环境下可通过 `./scripts/bootstrap_env.sh` 与 Gradle 前置 `syncBinaryAssets` 任务从最新 GitHub Release APK 自动无损补齐）。
   - **按指令决定是否安装真机与发布**：
     - 仅当用户要求安装到连接的手机/平板时执行 `adb install -r build/SoundTracker.apk`；若用户说明“只编译打包、不安装”，则只生成 `build/SoundTracker.apk`。
     - 未经用户明确要求，**不要擅自执行 `git commit`、`git push` 或 `./scripts/publish_release.sh` 发版**。
   - **大文件导航规范**：核心源码体量较大（`MelodyStudioScreen.kt` ~11k 行、`StudioViewModel.kt` ~7.1k 行、`StaffScoreEngraver.kt` ~5.9k 行、`StudioScreen.kt` ~5.2k 行、`ArrangerScreen.kt` ~3.8k 行、`melody_synth.cpp` ~3.2k 行、`JianpuScoreEngraver.kt` ~1.9k 行、`JianpuNotationModel.kt` ~1.0k 行），修改前应优先用 `rg` 精准定位行号再分段读取，避免盲目整文件通读。

---

## 二、项目架构与源码模块地图

### 1. 全局入口、Manifest 约定与状态中枢
- `app/src/main/java/com/soundtracker/app/SoundTrackerApp.kt`：
  - 全局 `Application`；冷启动异步执行 `SessionWorkspaceManager.performColdStartSweep`（清空 `cacheDir/workspace_tmp`）、`NativeAudioEngine.cleanupLegacyModelCache` 与 `AppUpdateManager.cleanupInstalledOrStaleApks`。
- `app/src/main/java/com/soundtracker/app/MainActivity.kt`：
  - 应用唯一 Activity（`launchMode="singleTop"`）；承载顶部品牌与存储占用清理胶囊、底部三大主工作台切换栏（`单曲处理` / `乐器打谱` / `多轨剪辑`）、系统 SAF 文件导入/导出 ActivityResultLauncher、外部 `ACTION_VIEW` / `ACTION_SEND`（音频及 `.stscore.json` 乐谱）拉起路由，以及 `onPause()` / `onStop()` 同步落盘钩子。
- `app/src/main/AndroidManifest.xml` & `app/src/main/res/xml/file_paths.xml`：
  - `MainActivity` 声明了 `android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|density|keyboardHidden"`（**旋转或折叠切换不会重建 Activity**，布局响应式依赖 Compose `BoxWithConstraints`）；配置 `largeHeap="true"`、`allowBackup="false"`；`FileProvider` 暴露三条共享路径：`cache/wechat_share_staging/`、`cache/apk_updates/`、`files/workspace_tracks/`。
- `app/src/main/java/com/soundtracker/app/service/SessionLifecycleService.kt`：
  - 历史 Manifest 兼容空桩；自动划后台清空音频功能已按产品需求关闭，所有用户音轨与工程均持久化由用户自主管理。
- `app/src/main/java/com/soundtracker/app/ui/StudioViewModel.kt`：
  - 全局单一数据源（Single Source of Truth：`StateFlow<StudioUiState>`），统一编排音频解码、AI 分离、实时预览、乐器打谱编辑、30 步 Undo/Redo 快照栈、防抖原子自动保存、多轨混音合成、多工程切换、分享导出与 OTA 更新。

### 2. 单曲处理工坊（`ui/StudioScreen.kt` + `audio/` + `dsp/` + `cpp/`）
- `audio/NetEaseCloudMusicManager.kt`：扫描本地网易云音乐目录，端侧通过 AES-128 元数据解包与 RC4 流解密无损还原原生 FLAC / MP3，零重编码损耗。
- `audio/AudioCodecHelper.kt`：基于 Android `MediaExtractor` + `MediaCodec` + `MediaMuxer` 的全格式本地音视频解码与 M4A (AAC 256kbps) 硬件编码导出。
- `audio/RealtimePitchAudioProcessor.kt`：同时提供挂载于 Media3 `ExoPlayer` 自定义音频管线的两大「边听边调」实时处理器：
  - `RealtimePitchAudioProcessor`：实时半音移调与 1 BPM 精度无级变速（桥接 C++ `RealtimePitchShifter`）；
  - `RealtimeVolumeAudioProcessor`：实时母带防破音音量放大（桥接 C++ `RealtimeVolumeMaximizer`）。
- `dsp/NativeAudioEngine.kt` + `app/src/main/cpp/`：JNI 桥接层（`soundtracker_jni.cpp`）与 C++17 核心 DSP 引擎：
  - `vocal_separator.cpp`：ONNX Runtime C API + `signalsmith-linear/fft.h` 驱动双模型伴奏提取（`inst_hq5_fp16weights.onnx` 全频段去人声 + `htdemucs_ft_vocals_fp16weights.onnx` 混合时频 Transformer + 双模型分频融合）。
  - `loudness_maximizer.cpp`：综合音频分析 `analyzeAudio`（ITU-R BS.1770-4 `LUFS`、4x 超采样真峰值 `dBTP`、20 频带对数谱通量梳状滤波自动 **BPM 测速**、12 维 **HPCP 色度调性检测**供打谱同步参考曲调号、波形包络峰值），以及离线 `boostVolumeTransparent` 与实时 `RealtimeVolumeMaximizer`（`-0.2 dBTP` 余量 5ms 前瞻立体声联动防破音限幅器）。
  - `pitch_shifter.cpp`：基于 Rubber Band v4.0.0（`R3 Finer` 多分辨率引擎）的离线双趟 `pitchShiftPolyphonic` 与低延迟流式 `RealtimePitchShifter` 移调变速。
  - `mp3_encoder.cpp`：静态编译 `libmp3lame` 输出 320kbps CBR 高品质 MP3；`wav_io.cpp` 负责 16-bit TPDF 三角概率密度抖动无损 WAV 读写。

### 3. 乐器打谱与五线谱工坊（`melody/` + `ui/MelodyStudioScreen.kt` + `cpp/melody_synth.cpp`）
- `melody/MelodyModels.kt`：
  - 统一高精度符号时间轴：`TICKS_PER_BEAT = 240`（四分音符），`TICKS_PER_STEP = 60`（十六分音符）。
  - 核心数据结构：`StudioInstrument`（12 种精选采样乐器：三角钢琴、温暖电钢、民谣吉他、指弹贝斯、管弦竖琴、钢片琴、八音盒、马林巴琴、温暖弦乐、长笛、萨克斯，以及人声合唱·啊 `0:52`；其中指弹贝斯单谱表使用实音低音谱号 `Bass Clef` 并默认路由至下行谱表）、`TimeSignature`（任意拍号）、`SwingPreset`、`TupletPreset`（二/三/五/六/七连音）、`StaffPart`（`TREBLE` 上行高音 / `BASS` 下行低音）、`DualKeyboardStaffRouting`、`MelodyScoreNote`（含显式谱表归属 `targetStaff`、连音元数据、圆滑线组 `slurGroupId`、奏法/重音/延长号、可选逐音音量覆盖 `volumeScale: Float?`）、`VoiceBalanceRole` / `VoiceBalancePreset` / `ResolvedNoteVoiceVolume`（全局 `upperVoiceVolume` / `lowerVoiceVolume`，`0%~150%`）、`resolveTieExtendTargets`、`MelodySnapshot`（Undo/Redo 快照）与 `MelodyStudioUiState`。
- `melody/MelodyKeySignature.kt`：完整五度圈大小调（`-7♭ ~ 0 ~ +7♯`）、中途转调事件 `ScoreKeySignatureEvent`，以及小节内临时升降还原号（`♯ / ♭ / ♮`）推导状态机。
- `melody/MelodyChords.kt`：谱表上方字母和弦标记 `ScoreChordSymbol`、跟随当前生效调号（含中途转调）的顺阶三和弦/顺阶七和弦智能推荐器、通用字母和弦文本解析器（`parseChordSymbol`，支持升降根音、大小七/属七/减七/半减七/挂留/加九/扩展音与 `/Bass` 斜杠转位）及温暖伴奏声部排布器（支持自动适配高音/低音乐器路由）。
- `melody/MelodyExpressions.kt`：段落力度（`pp~ff`/`sfz`/`fp`）、渐强渐弱发夹线（`cresc.`/`dim.`）、奏法（跳音/顿音/保持音/半连音/圆滑线 Legato/延长记号 `𝄐`）、速度术语及变速曲线（`rit.`/`accel.`/`a tempo`），以及**统一音频事件编译器 `ScoreExpressionCompiler`**（将谱面音符、连线滑音/柔弓/颤音表现力参数、高/低声部音量平衡与逐音覆盖 `resolveNoteVoiceVolumes` + `NoteSynthFlags.SUPPRESS_VELOCITY_CRISP`、表情变速与上方和弦伴奏统一编译为采样帧级时间表，同时驱动实时试听、重叠音组预览 `buildVoiceGroupPreviewEvents` 与离线 WAV 导出）。
- `melody/StaffScoreEngraver.kt`：
  - 三端同源五线谱排版与渲染引擎：支持**整页多行纵向滚动谱（`PAGE_SCROLL`）**、**单行横向卷轴谱（`SINGLE_STRIP`）**以及 **A4 印刷级纯矢量 PDF（`exportScoreToPdfFile`）**。
  - 支持可选双行钢琴大谱表（`Grand Staff`，含行首古典花括号联谱号 `{`）与单行低音谱表（指弹贝斯）、上下行独立补齐休止符与符干方向、跨行行首 `tiedFromPrev` 接入延音弧线（整页谱与矢量 PDF 共享，单行谱不重复绘制）、单点空白智能拍位四舍五入吸附与可拖拽红虚线水滴游标（`mapPageTouchToTickAndStaff` / `mapTouchToTickAndStaff` + 实时拍位气泡 + `◀ [小节:拍] ▶` 步进微调胶囊），以及多层记号垂直防碰撞排版；交互屏幕五线谱对静音音符淡化并对手动音量覆盖显示微点，导出 PDF 保持纯净。
- `melody/JianpuNotationModel.kt` & `melody/JianpuScoreEngraver.kt`：
  - 可选**首调唱名法**（小调采用关系大调首调、以 `6` 为主音）A4 竖版纯矢量简谱 PDF 排版与导出引擎（`ScorePdfNotation`、`JianpuNotationBuilder`、`JianpuScoreEngraver.exportScoreToPdfFile`，文件名自动追加 `_简谱.pdf`，导出弹窗默认关闭「导出简谱乐谱」复选框以维持五线谱默认导出）。
  - 覆盖全部 15 个五度圈大小调与中途转调、同小节临时升降还原号、增减时线与休止符展开、高低音点分层、同拍和弦叠排与重叠琶音规整、单/双行钢琴大谱表 `{`、连音/延音线/圆滑线、和弦/速度/力度记号及密集小节自动断行；`JianpuNotationModel.kt` 保持纯 Kotlin 以便 JVM 单测直接覆盖。
- `melody/MelodyProjectRepository.kt`：版本化 `.stscore.json` 本地多项目存档管理、跨设备导入导出，以及防杀进程丢数据的实时防抖自动保存草稿（`__autosave_draft__`）。
- `melody/KeyboardLayoutPreferences.kt`：通过 `SharedPreferences` 按 `(手机/平板 × 横竖屏 × 单/双排键盘)` 组合键独立持久化键盘高度、宽度占比、琴键宽度、八度滚动位置与双排折叠状态，以及防误触配置。
- `melody/MelodyRealtimePlayer.kt` + `cpp/melody_synth.cpp`：基于 `TinySoundFont` (`tsf.h`，已扩展 `tsf_load_memory_s16_nocopy` `mmap` 零拷贝直读、4 点 Catmull-Rom 三次插值与可控力度增益曲线) 的双 SoundFont 隔离合成引擎——三角钢琴独占 192 复音 `grand_piano.sf2`（Salamander Yamaha C5 8 力度层相位对齐真立体声、柔美力度映射、毛毡起音、音乐厅 3 段声学均衡与早期反射、高音区无止音余韵），其余 11 种乐器走 `studio_instruments.sf2`（含温暖弦乐与人声合唱的 `ExpressiveMode` 柔起音、圆滑线滑音与尾音颤音表现力调制）；统一支持房间/大厅混响、节拍器、任意进度 `seekTransport` 试听与离线 `.wav` 渲染。

### 4. 多轨切片与混剪工作台（`arranger/` + `ui/ArrangerScreen.kt` + `cpp/multi_track_mixer.cpp`）
- `arranger/ArrangerModels.kt`：支持 1~10 条弹性音轨、双指缩放时间轴（`6 ~ 120 dp/s`）、中心指针分割、左右裁剪把手、跨轨拖拽磁吸、单段音量、`30` 步撤销重做，以及**可调余弦淡入/淡出系统**（默认 `2.0s`，支持单边最长达到片段完整时长、重叠淡化按比例归一化、`0.1s` 步进与动态滑块上限；底部检查器拆分为 `裁剪/位置`、`音量`、`淡入淡出` 独立子页签与精细弹窗，波形区同步绘制余弦衰减曲线）。
- `arranger/ArrangerProjectRepository.kt`：对齐乐器打谱的**多工程本地存档与实时自动保存仓库**（`filesDir/arranger_projects/proj_<id>.starranger.json` + `autosave_latest.starranger.json`，`tmp` + `fsync` + 原子 `rename`）；顶栏展示可编辑工程名与 `✓ 已存·工程` 实时同步胶囊，支持多工程并行的新建空白工程、立即同步保存、另存副本、一键读取切换、重命名与删除。
- `arranger/MultiTrackRealtimePlayer.kt` + `cpp/multi_track_mixer.cpp`：Kotlin 侧 `AudioTrack` 低延迟推流线程 + C++ POSIX `pread` 无锁随机读取文件切片引擎，杜绝多轨相位漂移与切口爆音，实时与离线同源支持单边超半长完整余弦淡入/淡出曲线及零淡化 `~1.45ms` 防爆音微斜坡。

### 5. 存储管理、持久化目录地图与应用内增量更新（`storage/` + `update/` + `scripts/`）
- `storage/SessionWorkspaceManager.kt` & `ShareCleanupWorker.kt`：管理工作台音轨、导出目录、多轨非 WAV 持久化解码缓存与微信后台上传宽限期延迟清理。
- `update/AppUpdateManager.kt` & `ApkDeltaPatcher.kt`：检测 GitHub Releases（`cli117/SoundTracker`），优先匹配当前已安装 APK 的 SHA-256 下载 `STPATCH1` 二进制增量差分包（约 `2~5 MiB`，节省 `>98%` 流量）在端侧流式合成完整签名 APK，支持官方直连与国内加速通道自动降级。
- **应用私有目录与持久化边界表（改存储/清理前必核对）**：
  | 路径 | 生命周期 | 用途说明 |
  |---|---|---|
  | `filesDir/workspace_tracks/` + `workspace_tracks_index.json` | 持久（仅用户手动清理） | 单曲处理工作台的所有音频文件与元数据索引 |
  | `filesDir/melody_projects/` | 持久 | 乐器打谱多工程 `proj_<id>.stscore.json` 与 `autosave_latest.stscore.json` |
  | `filesDir/arranger_projects/` | 持久 | 多轨剪辑多工程 `proj_<id>.starranger.json` 与 `autosave_latest.starranger.json` |
  | `filesDir/arranger_pcm_cache/` | 持久（随源音轨删除清理孤儿，缺失可自愈） | 多轨非 WAV 音轨解码后的 `arranger_pcm_<trackId>.wav` 切片底稿 |
  | `SharedPreferences`（`KeyboardLayoutPreferences`） | 持久 | 按设备与横竖屏保存键盘宽高/滚动位置与防误触档位 |
  | `cacheDir/workspace_tmp/` | **冷启动自动清空** | 临时解码/导出/PDF 中转缓冲，**绝不可存放需要跨重启保留的数据** |
  | `cacheDir/wechat_share_staging/` | 延迟自动清理（`ShareCleanupWorker`） | 微信直享 / 系统分享临时中转文件 |
  | `cacheDir/apk_updates/` | 安装后下次启动自动清理 | OTA 下载的 APK 与 `.stpatch` 临时文件 |

---

## 三、构建、单元测试、真机调试与发版命令

### 1. 环境变量、新机免 Android Studio 引导、编译与单元测试
全新 `git clone` 的机器（无需安装 Android Studio）只需先执行一次一键环境引导脚本，会自动下载官方 JDK 17（`.tools/jdk`）、Android NDK r27c（`.tools/android-ndk`）、Android SDK 命令行包（`android-35` / `build-tools;34.0.0` / `cmake;3.22.1` / `adb`），并从最新 GitHub Release APK 自动无损解包补齐 6 个未入库二进制资产（2 个 `.onnx` + 2 个 `.sf2` + 2 个 `libonnxruntime.so`）：

```bash
# 全新机器一键补齐命令行工具链与 6 个二进制资产（可用 --check 仅检查状态）
./scripts/bootstrap_env.sh
```

> **Gradle 自动补资产机制**：`app/build.gradle.kts` 已注册 `syncBinaryAssets` 前置任务（挂接在 `preBuild`、`merge*Assets`、`merge*JniLibFolders` 与 `test*UnitTest` 之前）。本机 6 个资产齐全时 `0ms` 跳过；若缺失则自动调用 `scripts/sync_binary_assets.py` 从最新 GitHub Release APK 零损补齐。

每次执行 Gradle 命令前导出环境变量：

```bash
export JAVA_HOME="$PWD/.tools/jdk"
export ANDROID_HOME="$HOME/Library/Android/sdk"

# 编译 Release 优化包（assembleRelease 会自动拷贝产物至 build/SoundTracker.apk）
./gradlew assembleRelease

# 运行 JVM 单元测试
./gradlew testDebugUnitTest
```

- **构建产物路径**：`build/SoundTracker.apk`（同 `app/build/outputs/apk/release/app-release.apk`，含无损三角钢琴音色库约 `587 MiB`）。
- **签名说明**：`app/build.gradle.kts` 中 `release` 构建显式配置了 `signingConfig = signingConfigs.getByName("debug")`，既支持 `adb install -r` 直接覆盖安装，也保证本地安装与 OTA 差分更新包签名严格一致，**请勿擅自修改签名配置**。
- **单元测试体系与约束**：
  - 现有 JVM 单测位于 `app/src/test/java/com/soundtracker/app/`（共 12 个测试类）：`arranger/ArrangerFadeTest.kt`、`arranger/ArrangerGainTest.kt`、`arranger/ArrangerProjectRepositoryTest.kt`、`melody/CelestaIntegrationTest.kt`、`melody/FingeredBassIntegrationTest.kt`、`melody/GrandPianoIntegrationTest.kt`、`melody/JianpuScoreEngraverTest.kt`、`melody/RhythmicNotationSplitterTest.kt`、`melody/StringsExpressionCompileTest.kt`、`melody/TieExtensionAndEngravingTest.kt`、`melody/VocalInstrumentsIntegrationTest.kt`、`melody/VoiceVolumeBalanceTest.kt`。
  - `app/build.gradle.kts` **仅引入纯 `junit:junit:4.13.2`（无 Robolectric / Mockito）**，因此单测中调用 `org.json.JSONObject`、`android.net.Uri` 或 `android.content.Context` 会抛出 `Method ... not mocked`。新增核心算法（淡化、编排、指纹、表达式编译、调号/和弦推导等）应保持纯 Kotlin 无 Android 依赖，以便直接纳入 `testDebugUnitTest`。

### 2. 真机 / 平板连接与调试命令（仅在用户要求安装或调试时执行）
```bash
export ANDROID_HOME="/Users/bytedance/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"

# 查看已连接设备（若同时连有手机与平板，后续命令加 -s <serial>）
"$ADB" devices -l

# 覆盖安装并保留应用内数据、乐谱与多轨工程存档
"$ADB" install -r build/SoundTracker.apk

# 启动应用主界面
"$ADB" shell am start -n com.soundtracker.app/.MainActivity

# 查看运行崩溃与 Native DSP 日志
"$ADB" logcat -d | grep -E "AndroidRuntime|soundtracker|FATAL"
```

### 3. GitHub Release 增量差分发版流程（仅在用户明确要求 release 时执行）
1. 在 `app/build.gradle.kts` 中递增 `versionCode`（如 `120 -> 121`）与 `versionName`（如 `"1.2.0" -> "1.2.1"`）。
2. 提交并推送代码到 `main` 分支（确保 APK 内嵌的 VCS commit SHA 与 Release 指向一致）。
3. 执行一键发版脚本（可传自定义 Release Notes 参数）：
   ```bash
   ./scripts/publish_release.sh
   ```
   该脚本会自动拉取最近两个已发布版本的历史 APK 到 `build/releases_archive/`，重新构建 `assembleRelease`，调用 `scripts/make_apk_patch.py` 生成并自校验 `.stpatch` 二进制差分包与 `update-manifest.json`，最后通过 `gh release` 一并上传至 `cli117/SoundTracker`。

---

## 四、UI 视觉、交互与代码规范

1. **Anthropic 暖色纸感编辑台设计体系（严禁暗黑霓虹风或默认紫色）**：
   - 全局复用 `ui/theme/Theme.kt` 中的语义色常量（注意历史命名对应的实际色彩）：
     - `StudioBg` (`#F5F2EA` 暖羊皮纸背景)、`StudioSurface` (`#FAF8F3` 暖象牙卡片)、`StudioSurfaceElevated` (`#EDE9DF` 暖砂内嵌底)、`StudioBorder` (`#E0DBD0` 1dp 细石线边框)；五线谱画布纸底固定使用 `#FAF7F0`。
     - `CyanPrimary`（实际为赤陶主色 `#C96442`）、`VioletAccent`（实际为深浓咖墨色 `#1F1E1B`）、`EmeraldLossless`（鼠尾草绿 `#2D6A4F`）、`WarmUmber`（暖棕 `#7D533E`）、`AmberMastering`（暖赭黄铜 `#B56E22`）、`DangerRed`（赤陶红 `#B83A32`）。
2. **恒定高度零跳动 & 手机/平板全布局紧凑适配**：
   - 工具栏、控制坞与参数面板在切换状态（如播放/停止、选中音符/片段/未选中、开启连音/连线）时应保持恒定高度，避免五线谱或时间轴上下跳动导致误触。
   - **Compose 顶栏/工具栏防挤压规范**：当同一 `Row` 左侧为自适应标题（`Modifier.weight(1f)`）、右侧为可横滑胶囊组时，右侧容器**必须先加 `.widthIn(max = ...)` 再加 `.horizontalScroll(rememberScrollState())`**（Modifier 顺序不可颠倒），否则 `horizontalScroll` 的无限固有宽度会在窄屏手机上把左侧 `weight(1f)` 标题挤压为 `0px`。
   - 打谱与多轨模块需同时兼顾：`平板横屏（宽屏双栏/单行工具坞）`、`平板竖屏`、`手机竖屏`、`手机横屏（短高度紧凑模式 isShortLandscape）` 以及 `单排/双排钢琴键盘` 与 `全屏看谱（收起键盘）` 模式。
3. **乐器打谱模块「四端同源 · 全链路闭环」规范**：
   凡在「乐器打谱」模块新增或修改任何记谱特性，**必须一次性打通以下 5 个环节**：
   1. **屏幕五线谱渲染与点按交互**：`StaffScoreEngraver` 的 `PAGE_SCROLL`（整页谱）与 `SINGLE_STRIP`（单行谱）均正确绘制并生成 `StaffHitTarget` 支持点选修改/删除；
   2. **矢量 PDF 导出**：`StaffScoreEngraver.exportScoreToPdfFile` 与（若涉及记谱/排版）`JianpuScoreEngraver.exportScoreToPdfFile` 同步矢量绘制（含跨行断开续画、行首接入延音弧线、行首调号与提示调号；不输出仅用于屏幕交互的辅助提示）；
   3. **真实音频生效（音画一致）**：接入 `MelodyExpressionCompiler`，确保实时试听（含任意位置 Seek 跳转）与「生成音轨」离线导出 `.wav` 听感完全一致；
   4. **Undo / Redo 支持**：编辑前调用 `pushMelodyUndoSnapshot()`，并将新增状态纳入 `MelodySnapshot`、`captureCurrentSnapshot` 与 `applySnapshotToState`；
   5. **版本化存档与实时自动保存**：在 `MelodyProjectRepository.kt` 中做好 JSON 序列化、向后兼容反序列化（`opt*` 默认值兜底），并将字段加入 `computeContentFingerprint` 以触发自动保存。
4. **Native C++ / CMake 规范**：
   - `app/src/main/cpp/CMakeLists.txt` 必须保留 `-Wl,-z,max-page-size=16384` 以兼容 Android 15/16+ 的 16KB 内存页对齐要求。
   - `rubberband` 静态库必须保留 `-fno-fast-math` 编译选项，防止破坏相位声码器与 Kaiser 重采样数值精度。
   - `app/build.gradle.kts` 中 `androidResources.noCompress += listOf("onnx", "sf2")` 不可移除，确保 Native 层可通过文件描述符零拷贝加载大模型与音色库。

---

## 五、历史已踩过的坑与防回归清单（必读）

1. **【延音踏板坑】管弦/持续音色开启延音后声音无限挂死（Forever Sustain） & 切乐器重置延音**：
   - **根因**：SF2 中温暖弦乐、人声合唱、长笛、萨克斯、温暖电钢等音色含有无限采样循环点（Loop），不同于钢琴/吉他/竖琴/八音盒/马林巴的自然衰减包络；若松键后不主动调度释放，声音会永远不消失。
   - **防回归**：`melody_synth.cpp` 在延音开启时必须严格按该键盘槽的 `sustainDurationSec`（支持 `0.030s ~ 10.000s` 自定义文本输入）到期后平滑释放包络；此外，**切换乐器音色时绝不可重置 `sustainPedal` 开关状态**。
2. **【看谱与试听效率坑】单行长条难以全局查错 & 试听只能从第 1 小节重头播**：
   - **防回归**：
     - 保持默认提供 `整页谱 (PAGE_SCROLL)` 多行上下滚动视图与 `全屏看谱` 一键收起琴键开关，让用户一眼扫视整页核对错音；
     - 试听默认从当前光标 `cursorTick` 起播，且**播放过程中点击谱面任意小节、拍位、音符或记号，必须立即通过 `seekTransport` 跳转到该位置继续试听**（另保留独立的 `|◀` 从头播放按钮）。
3. **【琴键防误触 vs 刮奏冲突坑】快弹误挂黑键/误拖八度条，但不能牺牲刮奏（Glissando）**：
   - **防回归**：严禁通过禁用横滑手势来防误触！必须维护 `PianoTouchGuardConfig` 的四重机制：① 黑键底部圆角内缩命中区、② 刮奏同层导轨锁定（从白键起滑全程只走白键、从黑键起滑可弹黑键五声刮奏）、③ 实时弹录模式自动过滤极短擦碰邻键鬼音、④ 弹录进行中或手指按住琴键时自动锁定键盘顶部的八度滚动条与高度调节条。
4. **【双行钢琴大谱表坑】禁靠固定音高（如 `midiNote < 56`）一刀切导致串行或自动开关大谱表**：
   - **防回归**：
     - 谱面是否渲染高低音大谱表（含花括号联谱号 `{`）**唯一取决于 `melody.grandStaffEnabled`**（即使当前没有任何低音音符，开启后也必须完整渲染上下两行五线谱；仅在读取无该字段的旧版存档且含低音音符时自动兼容开启）。
     - 开启双行模式后，音符与休止符画在哪一行由 `note.resolvedStaffPart(true)` 显式决定；步进覆盖、同拍叠音、退格删除、同音延音连线（Tie）与异音圆滑线（Slur）**必须按 `StaffPart`（上行 `TREBLE` / 下行 `BASS`）严格隔离**，先写完上行再点回前面小节写下行时绝不可顶掉或切断上行旋律。
5. **【Compose 谱面缓存不刷新坑】`InteractiveStaffScoreCanvas` 的 `remember` Key 遗漏**：
   - **防回归**：`MelodyStudioScreen.kt` 中计算整页谱排版的 `pageLayout = remember(...)` 必须完整列出所有影响谱面几何的字段（`grandStaffEnabled`, `singleStaffUsesBassClef`, `timeSignature`, `totalBars`, `notes`, `chordSymbols`, `showChordSymbols`, `dynamicMarks`, `hairpins`, `tempoEvents`, `keySignatureEvents`）。后续若新增任何谱面元素，务必加入该 `remember` 依赖列表。
6. **【五线谱多层记号重叠坑】和弦标记、速度记号、圆滑线、变调框互相打架**：
   - **防回归**：`StaffScoreEngraver.kt` 上方区域必须维持严格的自下而上垂直分层避让：五线谱顶线与高加线音符 → 跳音/重音/连音括号/圆滑线弧顶/延长号 `𝄐` → 小节号与中途变调胶囊 → **谱表上方字母和弦标记（`renderSystemChordSymbols`）** → **速度术语与变速标记（`renderSystemTempoEvents`，根据和弦层占高动态上移 `extraTopClearanceY`）**；下方区域则为低加线音符/圆滑线 → 力度记号（`pp~ff`）与渐强渐弱发夹线。
7. **【音符工具栏宽度与主界面防堆砌坑】步进时值按钮禁止堆砌冗余汉字 & 低频设置统一进二级面板**：
   - **防回归**：
     - 步进打谱栏中的 8 种音符时值按钮仅渲染清晰的五线谱音符矢量图标（全/二分/四分/八分/十六分及附点图标）并保持易点击宽度，**不要在每个音符图标旁重复写“四分音符/附点八分音符”等汉字**以免窄屏频繁横滑；文字标签仅保留给 `休止符`、`延音连线⌒`、`乐句连线⌢`、`记号·表情`、`+和弦标记`、`同拍叠音` 等高频功能胶囊。
     - 乐器打谱主界面保持「单行统一顶栏 + 五线谱画布 + 拇指控制坞 + 极简琴键顶条」四层清爽结构；低频设置（谱面视图切换、大谱表开关、和弦显示/发声开关、混响、延音秒数、Swing、循环、双排键盘与路由、键宽重置、防误触、示例曲与清空）统一收纳在顶栏 `⚙️ 设置`（`MelodyStudioSettingsDialog`）二级面板中，后续新增低频偏好项也应优先放入该面板而非平铺到主界面。
8. **【自然衰减乐器 `noteOff` 失效与空拍嗡嗡拖尾坑】`isVoiceReleasable` 误杀打击/弹拨乐器 & 纯正弦尾音合唱拍频**：
   - **根因**：`GeneralUser GS` 中钢琴、电钢、钢片琴、贝斯、吉他、竖琴、八音盒、马林巴的 SF2 `sustainVolEnv` 天生为 `960~1000`（`ampenv.sustain <= 0.0001f`），起音即进入 `TSF_SEGMENT_DECAY`。若 `isVoiceReleasable()` 盲目排除 `segment == DECAY && sustain <= 0.0001f`，会导致松键、空拍休止符与跳音（Staccato）的 `noteOff` 全部失效，长循环采样（如钢片琴 5~8.8s 纯正弦尾音）持续叠音嗡嗡作响；此外纯正弦钟声叠加 LFO 合唱也会产生低频拍频。
   - **防回归**：`melody_synth.cpp` 中的 `isVoiceReleasable()` 必须仅对原始持续音区（`v->region->ampenv.sustain > 0.01f`，如弦乐/人声合唱/长笛/萨克斯）才将 `DECAY + sustain<=0.0001f` 视为已释放；新增类似钢片琴的打击乐 SF2 Preset 时，必须在 `prepareLoadedSoundFontPresets` 校准合理的自然衰减与毛毡制音释放时长，并避免给纯钟声/木琴类音色叠加 LFO 合唱。
9. **【多轨多工程自动保存与缓存自愈坑】跨工程撤销串改 & 播放刷新循环写盘 & 非 WAV 缓存丢失**：
   - **防回归**：
     - 切换、新建或删除当前多轨工程前必须先同步执行 `flushArrangerAutoSaveImmediate()` 再清空 `arrangerUndoStack` / `arrangerRedoStack`，避免在新工程误触撤销把旧工程切片覆盖写入；
     - `ArrangerProjectRepository.computeContentFingerprint` 必须排除 `isPlaying`、`playheadMs`、`canUndo`、`canRedo`、`lastAutoSavedAtMs`、`savedProjects`、`autoSaveDraftSummary`，防止 `40fps` 播放刷新或保存后列表刷新引发递归写盘；
     - 非 WAV 音频送入多轨的解码 WAV 必须落在持久目录 `filesDir/arranger_pcm_cache/`（严禁放回冷启动会清空的 `cacheDir/workspace_tmp/`），读取或恢复工程时若缓存缺失且源音轨仍在，需保留切片预览并在后台自动重建。
10. **【延音连线误选前一音符 & 跨行行首缺弧线坑】**：
    - **防回归**：点击「延音连线⌒」时 `resolveTieExtendTargets` 必须优先延长当前选中的单个音符（再推进光标至其新末尾），避免在点选音符或「同拍叠音:开」模式下光标停在起点时误延结束在光标处的前一拍音符；无选中音符时再按光标末尾匹配整组叠音。整页谱与矢量 PDF 遇到跨行行首 `tiedFromPrev` 续延音符时，必须在左侧补画接入延音弧线并避让谱号、调号与跨行提示升降号（单行横滚谱不重复绘制）。
11. **【声部音量平衡误触脆起音 & PDF 误印提示坑】**：
    - **防回归**：`upperVoiceVolume` / `lowerVoiceVolume` 与单音 `volumeScale` 必须在 `pp~ff` 动态与重音计算之后乘算；当声部放大 `>100%` 且原始力度未达重音阈值时，必须附带 `NoteSynthFlags.SUPPRESS_VELOCITY_CRISP`（C++ `kSynthFlagSuppressVelCrisp`），防止弦乐/合唱等误触发突强脆起音。静音音符浅灰淡化与手动覆盖暖色微点**仅绘制在交互屏幕五线谱**，导出五线谱或简谱 PDF 时严禁带入；新增声部音量字段需保持纳入 `MelodySnapshot` 与 `MelodyProjectRepository`（含向后兼容 `opt*` 与指纹计算）。
