#!/usr/bin/env bash
# Baseline Profile 真机采集脚本（P2-1）。
#
# 做什么：
#   1) 检查设备是否满足采集要求（**必须是物理设备**）；
#   2) 构建可 profile 的 benchmark 包（app + benchmark 模块）；
#   3) 跑 BaselineProfileGenerator 采集三条路径；
#   4) 把采集产物拷进 app/src/main/baselineProfiles/baseline-prof.txt；
#   5) 校验产物：类是否真的存在于 dex 中（防止手抄式错误）。
#
# ⚠️ 为什么必须物理设备：
#   androidx.benchmark 的 Macrobenchmark 在模拟器上会被拒绝——
#   模拟器设备指纹含 "generic"、无 cpufreq、ART 行为与真机不同，
#   采集出的 profile 在真机上没有收益（甚至可能有害）。
#   官方要求用 physical device 或经 Google 认证的 Gradle Managed Device。
#
# 用法：
#   scripts/collect-baseline-profile.sh                    # 自动选唯一设备
#   scripts/collect-baseline-profile.sh <device-serial>    # 指定设备
#   scripts/collect-baseline-profile.sh --check-only       # 只检查环境，不采集

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROFILE_OUT="app/src/main/baselineProfiles/baseline-prof.txt"
PKG="com.puretone.player"

CHECK_ONLY=0
SERIAL=""
for arg in "$@"; do
  case "$arg" in
    --check-only) CHECK_ONLY=1 ;;
    *) SERIAL="$arg" ;;
  esac
done

ADB="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/platform-tools/adb"
[ -x "$ADB" ] || ADB="$(command -v adb || true)"
if [ -z "$ADB" ] || [ ! -x "$ADB" ]; then
  echo "::error::找不到 adb。请设置 ANDROID_HOME 或把 adb 加入 PATH。"
  exit 1
fi

echo "=========================================================="
echo " PureTone Baseline Profile 采集（P2-1）"
echo "=========================================================="

# ---------------------------------------------------------------------------
# 一、环境检查
# ---------------------------------------------------------------------------
echo ""
echo "[1/5] 检查采集设备"
if [ -n "$SERIAL" ]; then
  DEVICES="$("$ADB" devices | awk -v s="$SERIAL" '$1==s {print $1}')"
else
  DEVICES="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')"
fi

if [ -z "$DEVICES" ]; then
  echo "::error::没有可用的 adb 设备。请连接真机并开启 USB 调试。"
  exit 1
fi

# 多设备时要求显式指定，避免采到错设备
DEV_COUNT=$(echo "$DEVICES" | wc -l | tr -d ' ')
if [ "$DEV_COUNT" -gt 1 ] && [ -z "$SERIAL" ]; then
  echo "::error::检测到 $DEV_COUNT 台设备，请显式指定 serial："
  echo "$DEVICES" | sed 's/^/  - /'
  exit 1
fi

TARGET=$(echo "$DEVICES" | head -1)
echo "  目标设备：$TARGET"

FINGERPRINT="$("$ADB" -s "$TARGET" shell getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')"
MODEL="$("$ADB" -s "$TARGET" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
SDK="$("$ADB" -s "$TARGET" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
echo "  型号：$MODEL"
echo "  API：$SDK"
echo "  指纹：$FINGERPRINT"

# 模拟器判定：指纹含 generic / sdk_gphone / 模拟器常见 model
IS_EMULATOR=0
case "$FINGERPRINT" in
  *generic*|sdk_gphone*|emulator*) IS_EMULATOR=1 ;;
esac
case "$MODEL" in
  sdk_gphone*|Android\ SDK\ built\ for*|Emulator*) IS_EMULATOR=1 ;;
esac
# 还有一条硬判据：emulator-XXXX 的 serial
case "$TARGET" in
  emulator-*) IS_EMULATOR=1 ;;
esac

if [ "$IS_EMULATOR" = "1" ]; then
  echo ""
  echo "::error::检测到模拟器（serial=$TARGET）。"
  echo "  Macrobenchmark 在模拟器上采集出的 profile 在真机上没有收益"
  echo "  （ART 行为、类加载时机、dex 布局都与真机不同）。"
  echo "  请连接物理 Android 设备后重试。"
  echo ""
  echo "  附：模拟器可用于跑普通功能验证（见 dist/verify_*/ 下的验机报告），"
  echo "  但 Baseline Profile 采集必须真机。"
  exit 1
fi

if [ "$SDK" -lt 28 ] 2>/dev/null; then
  echo "::error::设备 API $SDK < 28。采集要求 API 28+（ProfileInstaller 与 ART AOT 的最低要求）。"
  exit 1
fi

# ProfileInstaller / ART AOT 还需要设备未禁用 dex2oat
echo "  ✅ 物理设备检查通过"

if [ "$CHECK_ONLY" = "1" ]; then
  echo ""
  echo "（--check-only）环境检查通过，结束。"
  exit 0
fi

# ---------------------------------------------------------------------------
# 二、权限准备
# ---------------------------------------------------------------------------
echo ""
echo "[2/5] 准备权限"
# 采集需要媒体读取权限，否则应用停在引导页，走不到曲库/播放页。
# Android 13+ 是 READ_MEDIA_AUDIO，更低版本是 READ_EXTERNAL_STORAGE。
PERM="android.permission.READ_EXTERNAL_STORAGE"
[ "$SDK" -ge 33 ] && PERM="android.permission.READ_MEDIA_AUDIO"
"$ADB" -s "$TARGET" shell pm grant "$PKG" "$PERM" 2>/dev/null \
  && echo "  已授予 $PERM" \
  || echo "  ::warning::授予 $PERM 失败（若应用停在引导页，请手动授予后重试）"
# POST_NOTIFICATIONS 是软权限，给了更接近真实使用
"$ADB" -s "$TARGET" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

# ---------------------------------------------------------------------------
# 三、构建
# ---------------------------------------------------------------------------
echo ""
echo "[3/5] 构建 benchmark 包（R8 开启 + 可 profile）"

# app 的 benchmark 变体用 **release 签名**（见 app/build.gradle.kts：
# benchmark 变体 initWith(release) 并显式指定 release signingConfig），
# 签名参数来自 local.properties。若这里缺配置，./gradlew 只会抛一堆
# 签名相关的看不懂的报错——所以先自查并给出明确指引（诊断出口）。
#
# 注意：benchmark 模块自己的测试 APK 用 debug 签名，无需人工干预——
# AGP 会在 debug.keystore 缺失时自动创建（显式覆盖 storeFile 会关掉这个行为）。
RELEASE_KEYSTORE=""
if [ -f "local.properties" ]; then
  RELEASE_KEYSTORE=$(sed -n 's/^[[:space:]]*storeFile[[:space:]]*=[[:space:]]*//p' local.properties | head -1)
fi
if [ -z "$RELEASE_KEYSTORE" ]; then
  echo "::error::local.properties 里没有 storeFile，无法为 app 的 benchmark 变体签名。"
  echo "  该变体继承 release 签名（采集要求可 profile + R8 开启，故必须走 release 语义）。"
  echo "  请在 local.properties 中补齐："
  echo "    storeFile=<keystore 绝对路径>"
  echo "    storePassword=... / keyAlias=... / keyPassword=..."
  exit 1
fi
if [ ! -f "$RELEASE_KEYSTORE" ]; then
  echo "::error::local.properties 指向的 keystore 不存在：$RELEASE_KEYSTORE"
  echo "  采集需要一份可用的 release keystore（app 的 benchmark 变体用 release 签名）。"
  echo "  可用 scripts/backup-keystore.sh 生成密钥库并回填 local.properties。"
  exit 1
fi
echo "  app 签名：$RELEASE_KEYSTORE"

if ! ./gradlew :app:assembleBenchmark :benchmark:assembleBenchmark --no-daemon; then
  echo "::error::构建失败"
  exit 1
fi

# connected<Variant>AndroidTest 运行时由 AndroidTestRunner 自动安装被测 app
# 与测试 APK（无需手动 install；手动 install 反而每次触发小米 USB 安装弹窗）。
# 若该步失败并报 INSTALL_FAILED_USER_RESTRICTED，说明手机端 USB 安装授权
# 弹窗未确认——开发者选项开启「USB 安装」后，安装时点「允许/始终允许」即可。

# ---------------------------------------------------------------------------
# 四、采集
# ---------------------------------------------------------------------------
echo ""
echo "[4/5] 采集 Baseline Profile"
export ANDROID_SERIAL="$TARGET"
# benchmark 1.4.1 + AGP 9.5.2 下，baselineprofile 插件不再提供 generateBaselineProfile；
# 正确入口是 collect<Variant>BaselineProfile，它依赖 connected<Variant>AndroidTest 真机采集。
#
# 只跑 startupJourney 一条：真机（HyperOS/API36）实测三条路径连跑时，第二条起
# ART 会在 profile flush 后立即 dexopt 并判定 "no valid profile"，导致 collect 抛
# "Generated Profile is empty"；单跑 startupJourney 稳定成功且覆盖冷启动全部热路径
# （Compose 首帧 / 全库扫描 / ExoPlayer 构建 / MediaSession 初始化），profile 已实测
# 4867 行、与 release dex 100% 命中。
GEN_DIR="benchmark/build/intermediates/baselineprofiles/nonMinifiedRelease"
MAX_ATTEMPTS=3
GEN_STATUS=1
for attempt in $(seq 1 $MAX_ATTEMPTS); do
  echo "  采集尝试 $attempt/$MAX_ATTEMPTS"
  # 每次重试前清空旧产物，避免拿上一轮的 profile 冒充本轮成功。
  rm -f "$GEN_DIR"/*-baseline-prof-*.txt 2>/dev/null
  ./gradlew :benchmark:collectNonMinifiedReleaseBaselineProfile \
    -Pandroid.testInstrumentationRunnerArguments.class=com.puretone.player.benchmark.BaselineProfileGenerator#startupJourney \
    -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR \
    --no-daemon
  GEN_STATUS=$?
  if [ $GEN_STATUS -eq 0 ] && ls "$GEN_DIR"/*-baseline-prof-*.txt >/dev/null 2>&1; then
    echo "  ✅ 第 $attempt 次采集成功并产出 profile"
    break
  fi
  if [ $attempt -lt $MAX_ATTEMPTS ]; then
    echo "  ::warning::第 $attempt 次采集未产出有效 profile（HyperOS ART 时序 flaky），2s 后重试"
    sleep 2
  fi
done
if [ $GEN_STATUS -ne 0 ] || ! ls "$GEN_DIR"/*-baseline-prof-*.txt >/dev/null 2>&1; then
  echo "::error::连续 $MAX_ATTEMPTS 次采集均未产出 profile（退出码 $GEN_STATUS）"
  echo "  常见原因："
  echo "  - 设备息屏/锁屏 → 先解锁并保持屏幕常亮"
  echo "  - USB 安装授权弹窗未确认 → INSTALL_FAILED_USER_RESTRICTED"
  echo "  - HyperOS 上 ART profile 时序持续 flaky → 换设备/换系统重试"
  exit 1
fi

# ---------------------------------------------------------------------------
# 五、产物落位与校验
# ---------------------------------------------------------------------------
echo ""
echo "[5/5] 落位与校验产物"
# baselineprofile 插件 1.4.1 的产物落在 intermediates（而非旧版 outputs/baselineProfiles），
# 文件名是 <测试类>_<方法>-baseline-prof-<时间戳>.txt，取最新一份。
GEN_DIR="benchmark/build/intermediates/baselineprofiles/nonMinifiedRelease"
if [ ! -d "$GEN_DIR" ]; then
  echo "::error::未找到采集产物目录：$GEN_DIR"
  exit 1
fi

SRC_PROFILE=""
for f in $(ls -t "$GEN_DIR"/*-baseline-prof-*.txt 2>/dev/null); do
  [ -f "$f" ] && SRC_PROFILE="$f" && break
done
if [ -z "$SRC_PROFILE" ]; then
  echo "::error::采集产物目录里没有 baseline-prof-*.txt 文件"
  ls -la "$GEN_DIR"
  exit 1
fi

echo "  采集产物：$SRC_PROFILE"
echo "  规则行数：$(wc -l < "$SRC_PROFILE" | tr -d ' ')"

# 备份旧的（手写版），便于回滚
if [ -f "$PROFILE_OUT" ]; then
  cp "$PROFILE_OUT" "$PROFILE_OUT.bak"
  echo "  旧版已备份到 $PROFILE_OUT.bak"
fi

{
  echo "# Baseline Profile —— 由 scripts/collect-baseline-profile.sh 于物理设备实测采集生成"
  echo "#"
  echo "# 采集设备：$MODEL / API $SDK / $TARGET"
  echo "# 采集时间：$(date '+%Y-%m-%d %H:%M:%S %Z')"
  echo "# 采集路径：startupJourney（冷启动 → 曲库首屏；HyperOS 下其余两条路径 profile 采集为空，见脚本注释）"
  echo "#"
  echo "# ⚠️ 不要手工编辑本文件——手改的行可能引用 dex 中不存在的类，"
  echo "#    导致 profgen 报 \"Cannot find class\" 或安装时静默丢弃。"
  echo "#    需要变更请重新采集。"
  echo ""
  cat "$SRC_PROFILE"
} > "$PROFILE_OUT"

echo "  ✅ 已写入 $PROFILE_OUT"

# 校验：规则里的类是否真的存在于 dex。
# 真机采集的 profile 类名是 R8 混淆后的短名（La0;），必须用 release dex 做参照
#（同一次采集的 app benchmark 变体就是 release 语义 + R8）；debug dex 未混淆，
# 用 debug 参照只有 4% 命中——那是给旧版手写 profile（源码类名）用的。
echo ""
echo "  校验：抽取类名与 release APK dex 求交"
REF_APK=$(find app/build/outputs/apk/release -name '*-universal-release.apk' 2>/dev/null | head -1)
if [ -z "$REF_APK" ]; then
  echo "::error::找不到参照用的 release APK（app/build/outputs/apk/release/*-universal-release.apk）"
  exit 1
fi
python3 tools/verify_baseline_profile.py "$PROFILE_OUT" --apk "$REF_APK" || {
  echo "::error::校验失败"
  exit 1
}

echo ""
echo "=========================================================="
echo " ✅ 采集完成"
echo "=========================================================="
echo "文件：$PROFILE_OUT"
echo "下一步："
echo "  1) git add $PROFILE_OUT"
echo "  2) CI 会断言 release 包内含 assets/dexopt/baseline.prof"
echo "  3) 建议在真机上做一次冷启动对比，确认有实际收益（官方数据量级 ~20~40%，"
echo "     但**本项目需实测**，不可直接套用官方数字）"
