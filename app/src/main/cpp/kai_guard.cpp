// ============================================================================
// KAI H9（2026-11-01 会员防护改造）：核心校验 native 化（可行部分）
//
// 目标：把请求 HMAC 与完整性信号计算从 Java 移到 native，配合 OLLVM 混淆，
// 让 Frida hook Java 侧拿不到真实 HMAC 输入、改 smali 也改不了判定结果。
//
// 导出（JNI，com.mobileagent.security.KaiNative）：
//   nativeHmacSha256(secret, payload) -> hex
//   nativeIntegritySignals(apkPath, mapsPath, statusPath) -> "k=v;k=v;..." 字符串
//       - tracer_pid
//       - frida_hit / hook_hit
//       - apk_sha256（native 自己读文件算，绕开 Java 层 hook）
//
// 实现说明：SHA-256/HMAC 自实现（不依赖 OpenSSL，避免额外链接）。
// ============================================================================

#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <cstdio>
#include <string>
#include <fstream>
#include <sstream>
#include <vector>
extern "C" {
#include "tweetnacl.h"
}

#define TAG "KAI_NATIVE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// ---------------------------- SHA-256 ----------------------------
namespace {

struct Sha256 {
    uint32_t h[8];
    uint64_t len;
    uint8_t buf[64];
    size_t idx;

    Sha256() { reset(); }

    void reset() {
        h[0] = 0x6a09e667; h[1] = 0xbb67ae85; h[2] = 0x3c6ef372; h[3] = 0xa54ff53a;
        h[4] = 0x510e527f; h[5] = 0x9b05688c; h[6] = 0x1f83d9ab; h[7] = 0x5be0cd19;
        len = 0; idx = 0;
    }

    static uint32_t rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

    void block(const uint8_t* p) {
        static const uint32_t K[64] = {
            0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
            0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
            0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
            0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
            0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
            0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
            0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
            0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2};
        uint32_t w[64];
        for (int i = 0; i < 16; i++) {
            w[i] = ((uint32_t)p[i*4] << 24) | ((uint32_t)p[i*4+1] << 16) |
                   ((uint32_t)p[i*4+2] << 8) | (uint32_t)p[i*4+3];
        }
        for (int i = 16; i < 64; i++) {
            uint32_t s0 = rotr(w[i-15],7) ^ rotr(w[i-15],18) ^ (w[i-15] >> 3);
            uint32_t s1 = rotr(w[i-2],17) ^ rotr(w[i-2],19) ^ (w[i-2] >> 10);
            w[i] = w[i-16] + s0 + w[i-7] + s1;
        }
        uint32_t a=h[0],b=h[1],c=h[2],d=h[3],e=h[4],f=h[5],g=h[6],hh=h[7];
        for (int i = 0; i < 64; i++) {
            uint32_t S1 = rotr(e,6) ^ rotr(e,11) ^ rotr(e,25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t t1 = hh + S1 + ch + K[i] + w[i];
            uint32_t S0 = rotr(a,2) ^ rotr(a,13) ^ rotr(a,22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t t2 = S0 + maj;
            hh=g; g=f; f=e; e=d+t1; d=c; c=b; b=a; a=t1+t2;
        }
        h[0]+=a; h[1]+=b; h[2]+=c; h[3]+=d; h[4]+=e; h[5]+=f; h[6]+=g; h[7]+=hh;
    }

    void update(const uint8_t* data, size_t n) {
        len += n;
        while (n > 0) {
            size_t take = 64 - idx;
            if (take > n) take = n;
            memcpy(buf + idx, data, take);
            idx += take; data += take; n -= take;
            if (idx == 64) { block(buf); idx = 0; }
        }
    }

    void final(uint8_t out[32]) {
        uint64_t bits = len * 8;
        uint8_t pad = 0x80;
        update(&pad, 1);
        uint8_t zero = 0;
        while (idx != 56) update(&zero, 1);
        uint8_t lenb[8];
        for (int i = 0; i < 8; i++) lenb[i] = (uint8_t)(bits >> (56 - i*8));
        update(lenb, 8);
        for (int i = 0; i < 8; i++) {
            out[i*4] = (uint8_t)(h[i] >> 24);
            out[i*4+1] = (uint8_t)(h[i] >> 16);
            out[i*4+2] = (uint8_t)(h[i] >> 8);
            out[i*4+3] = (uint8_t)h[i];
        }
    }
};

std::string toHex(const uint8_t* p, size_t n) {
    static const char* hex = "0123456789abcdef";
    std::string out;
    out.reserve(n * 2);
    for (size_t i = 0; i < n; i++) {
        out.push_back(hex[p[i] >> 4]);
        out.push_back(hex[p[i] & 0x0f]);
    }
    return out;
}

std::string sha256Hex(const std::string& data) {
    Sha256 s;
    s.update(reinterpret_cast<const uint8_t*>(data.data()), data.size());
    uint8_t out[32];
    s.final(out);
    return toHex(out, 32);
}

std::string hmacSha256Hex(const std::string& key, const std::string& msg) {
    uint8_t k[64];
    memset(k, 0, sizeof(k));
    if (key.size() > 64) {
        std::string kh = sha256Hex(key);
        // kh 是 hex 字符串，HMAC 需要原始 32 字节；这里解密 hex
        for (int i = 0; i < 32; i++) {
            auto hexv = [](char c) -> int {
                if (c >= '0' && c <= '9') return c - '0';
                if (c >= 'a' && c <= 'f') return c - 'a' + 10;
                return c - 'A' + 10;
            };
            k[i] = (uint8_t)((hexv(kh[i*2]) << 4) | hexv(kh[i*2+1]));
        }
    } else {
        memcpy(k, key.data(), key.size());
    }
    uint8_t ipad[64], opad[64];
    for (int i = 0; i < 64; i++) {
        ipad[i] = k[i] ^ 0x36;
        opad[i] = k[i] ^ 0x5c;
    }
    sha256Hex(""); // no-op 保持符号（不影响结果，防止过度优化）
    Sha256 inner;
    inner.update(ipad, 64);
    inner.update(reinterpret_cast<const uint8_t*>(msg.data()), msg.size());
    uint8_t ih[32];
    inner.final(ih);
    Sha256 outer;
    outer.update(opad, 64);
    outer.update(ih, 32);
    uint8_t oh[32];
    outer.final(oh);
    return toHex(oh, 32);
}

std::string readFile(const std::string& path, size_t maxBytes) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return "";
    std::string out;
    char buf[4096];
    while (f && out.size() < maxBytes) {
        f.read(buf, sizeof(buf));
        out.append(buf, (size_t)f.gcount());
    }
    return out;
}

std::string fileSha256(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return "";
    Sha256 s;
    char buf[64 * 1024];
    while (f) {
        f.read(buf, sizeof(buf));
        std::streamsize n = f.gcount();
        if (n > 0) s.update(reinterpret_cast<const uint8_t*>(buf), (size_t)n);
    }
    uint8_t out[32];
    s.final(out);
    return toHex(out, 32);
}

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobileagent_security_KaiNative_nativeHmacSha256(
    JNIEnv* env, jclass, jstring secret, jstring payload) {
    std::string k = jstr(env, secret);
    std::string m = jstr(env, payload);
    std::string out = hmacSha256Hex(k, m);
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobileagent_security_KaiNative_nativeIntegritySignals(
    JNIEnv* env, jclass, jstring apkPath) {
    std::string apk = jstr(env, apkPath);
    std::string out;

    // TracerPid
    std::string status = readFile("/proc/self/status", 64 * 1024);
    int tracer = -1;
    size_t tp = status.find("TracerPid:");
    if (tp != std::string::npos) {
        tracer = atoi(status.c_str() + tp + 10);
    }
    out += "tracer_pid=" + std::to_string(tracer) + ";";

    // /proc/self/maps Hook 痕迹
    std::string maps = readFile("/proc/self/maps", 4 * 1024 * 1024);
    std::string lower = maps;
    for (auto& ch : lower) ch = (char)tolower((unsigned char)ch);
    bool hook = lower.find("frida") != std::string::npos ||
                lower.find("gum-js") != std::string::npos ||
                lower.find("libsubstrate") != std::string::npos ||
                lower.find("lsposed") != std::string::npos ||
                lower.find("libxposed") != std::string::npos;
    out += std::string("hook_hit=") + (hook ? "1" : "0") + ";";

    // APK 文件哈希（native 直接读，绕开 Java 层可能的 hook）
    if (!apk.empty()) out += "apk_sha256=" + fileSha256(apk) + ";";
    return env->NewStringUTF(out.c_str());
}

// P0-1（第三版收尾）：native attestation 绑定 APK。
// 从 /proc/self/maps 找本进程真实 base.apk（不接受 Java 传路径），自己算 APK SHA-256；
// 与 Java 传来的 package/cert/versionCode 一起，用 device_secret 对
//   challenge\napk_sha256\ncert_sha256\npackage\nversionCode
// 做 HMAC，返回 JSON。服务端验签 + APK/证书白名单；重签包哈希/证书不同 → 拒绝。
extern "C" JNIEXPORT jstring JNICALL
Java_com_mobileagent_security_KaiNative_nativeAttest(
    JNIEnv* env, jclass, jstring secret, jstring challenge,
    jstring packageName, jstring certSha256, jint versionCode) {
    std::string key = jstr(env, secret);
    std::string ch = jstr(env, challenge);
    std::string pkg = jstr(env, packageName);
    std::string cert = jstr(env, certSha256);
    if (key.empty() || ch.empty() || pkg.empty() || cert.empty()) return env->NewStringUTF("");

    // 找本进程映射的 base.apk（兼容 split APK 的 base.apk 行）
    std::string maps = readFile("/proc/self/maps", 8 * 1024 * 1024);
    std::string apkPath;
    size_t pos = 0;
    while (pos < maps.size()) {
        size_t end = maps.find('\n', pos);
        if (end == std::string::npos) end = maps.size();
        std::string line = maps.substr(pos, end - pos);
        if (line.find("base.apk") != std::string::npos) {
            size_t sp = line.rfind(' ');
            if (sp != std::string::npos) {
                std::string p = line.substr(sp + 1);
                if (!p.empty() && p[0] == '/') { apkPath = p; break; }
            }
        }
        pos = end + 1;
    }
    if (apkPath.empty()) return env->NewStringUTF("");
    std::string apkSha = fileSha256(apkPath);
    if (apkSha.empty()) return env->NewStringUTF("");

    std::string ver = std::to_string((int)versionCode);
    std::string payload = ch + "\n" + apkSha + "\n" + cert + "\n" + pkg + "\n" + ver;
    std::string sig = hmacSha256Hex(key, payload);
    if (sig.empty()) return env->NewStringUTF("");

    std::string json = "{\"apk_sha256\":\"" + apkSha + "\",\"cert_sha256\":\"" + cert +
        "\",\"package\":\"" + pkg + "\",\"version_code\":" + ver +
        ",\"sig\":\"" + sig + "\"}";
    return env->NewStringUTF(json.c_str());
}
extern "C" JNIEXPORT jint JNICALL
Java_com_mobileagent_security_KaiNative_nativeValidateKaiEndpoint(
    JNIEnv* env, jclass, jstring scheme, jstring host, jint port) {
    std::string sc = jstr(env, scheme);
    std::string h = jstr(env, host);
    // 开源版：仓库不内置任何私有域名。这里只做"协议 + host 非空 + 端口合法"的通用校验，
    // 具体 host 白名单由 Kotlin 层（KaiEndpointGuard）按构建期注入的地址判断。
    if (sc != "https") return 0;
    if (h.empty()) return 0;
    const int p = (int)port;
    return (p > 0 && p <= 65535) ? 1 : 0;
}

// ---------------- 2026-11-08 P0-1：Ed25519 验签（native） ----------------
// 用途：验证服务端 /api/kai/sync/* 响应的 X-KAI-Sync-Sig（base64 Ed25519 签名）。
// TweetNaCl 公钥验签，不依赖 OpenSSL；公钥由 Kotlin 层内置常量传入（32 字节 base64）。
// 失败返回 0（调用方必须 fail-closed，不得把未验签数据当官方云端）。

static int b64val(char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

static bool b64decode(const std::string& in, std::vector<uint8_t>& out) {
    out.clear();
    int buf = 0, bits = 0;
    for (char ch : in) {
        if (ch == '=' || ch == '\n' || ch == '\r' || ch == ' ' || ch == '\t') continue;
        int v = b64val(ch);
        if (v < 0) return false;
        buf = (buf << 6) | v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out.push_back((uint8_t)((buf >> bits) & 0xFF));
        }
    }
    return true;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobileagent_security_KaiNative_nativeVerifyEd25519(
    JNIEnv* env, jclass, jstring publicKeyB64, jstring messageUtf8, jstring signatureB64) {
    std::string pkB64 = jstr(env, publicKeyB64);
    std::string msg = jstr(env, messageUtf8);
    std::string sigB64 = jstr(env, signatureB64);
    std::vector<uint8_t> pk, sig;
    if (!b64decode(pkB64, pk) || pk.size() != 32) return 0;
    if (!b64decode(sigB64, sig) || sig.size() != 64) return 0;
    if (msg.empty()) return 0;

    std::vector<uint8_t> sm(sig.size() + msg.size());
    memcpy(sm.data(), sig.data(), sig.size());
    memcpy(sm.data() + sig.size(), msg.data(), msg.size());
    std::vector<uint8_t> out(sm.size());
    unsigned long long outLen = 0;
    if (crypto_sign_open(out.data(), &outLen, sm.data(), (unsigned long long)sm.size(), pk.data()) != 0) return 0;
    if (outLen != msg.size()) return 0;
    if (memcmp(out.data(), msg.data(), msg.size()) != 0) return 0;
    return 1;
}
