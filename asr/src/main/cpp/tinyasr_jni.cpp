#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sched.h>
#include <string>
#include <vector>

#include "tinyasr.h"
#include "tinylid.h"

#define LOG_TAG "UOAI-TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

/**
 * Safely converts arbitrary UTF-8 bytes (including 3-byte Devanagari/Indic/CJK and 4-byte codepoints)
 * into a Java String via UTF-16 (`env->NewString`) so ART never aborts on Modified UTF-8 checks.
 */
jstring utf8ToJString(JNIEnv * env, const char * utf8) {
    if (!utf8 || utf8[0] == '\0') {
        static const jchar empty = 0;
        return env->NewString(&empty, 0);
    }
    const auto * bytes = reinterpret_cast<const uint8_t *>(utf8);
    const size_t len = std::strlen(utf8);
    std::vector<jchar> utf16;
    utf16.reserve(len);

    size_t i = 0;
    while (i < len) {
        const uint8_t b0 = bytes[i];
        if (b0 < 0x80) {
            utf16.push_back(static_cast<jchar>(b0));
            i += 1;
        } else if ((b0 & 0xE0) == 0xC0) {
            if (i + 1 >= len) break;
            const uint8_t b1 = bytes[i + 1];
            if ((b1 & 0xC0) == 0x80) {
                uint32_t cp = ((b0 & 0x1Fu) << 6) | (b1 & 0x3Fu);
                if (cp >= 0x80) utf16.push_back(static_cast<jchar>(cp));
                i += 2;
            } else {
                i += 1;
            }
        } else if ((b0 & 0xF0) == 0xE0) {
            if (i + 2 >= len) break;
            const uint8_t b1 = bytes[i + 1];
            const uint8_t b2 = bytes[i + 2];
            if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80) {
                uint32_t cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
                if (cp >= 0x800 && !(cp >= 0xD800 && cp <= 0xDFFF)) {
                    utf16.push_back(static_cast<jchar>(cp));
                }
                i += 3;
            } else {
                i += 1;
            }
        } else if ((b0 & 0xF8) == 0xF0) {
            if (i + 3 >= len) break;
            const uint8_t b1 = bytes[i + 1];
            const uint8_t b2 = bytes[i + 2];
            const uint8_t b3 = bytes[i + 3];
            if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 && (b3 & 0xC0) == 0x80) {
                uint32_t cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) |
                              ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
                if (cp >= 0x10000 && cp <= 0x10FFFF) {
                    cp -= 0x10000;
                    utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
                    utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
                }
                i += 4;
            } else {
                i += 1;
            }
        } else {
            i += 1;
        }
    }

    if (utf16.empty()) {
        static const jchar empty = 0;
        return env->NewString(&empty, 0);
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

std::string jstringToStd(JNIEnv * env, jstring js) {
    if (!js) return "";
    const char * raw = env->GetStringUTFChars(js, nullptr);
    if (!raw) return "";
    std::string out(raw);
    env->ReleaseStringUTFChars(js, raw);
    return out;
}

std::string jsonEscape(const std::string & in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (unsigned char c : in) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    return out;
}

std::string toLowerAscii(std::string s) {
    for (char & c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

bool readFileBytes(const std::string & path, std::vector<uint8_t> & out) {
    out.clear();
    if (path.empty()) return false;
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) return false;
    const std::streamsize size = ifs.tellg();
    if (size <= 0) return false;
    out.resize(static_cast<size_t>(size));
    ifs.seekg(0, std::ios::beg);
    return static_cast<bool>(ifs.read(reinterpret_cast<char *>(out.data()), size));
}

int detectBigCoreCount() {
    int cap[CPU_SETSIZE];
    int n = 0;
    int maxCap = 0;
    for (; n < CPU_SETSIZE; ++n) {
        char path[80];
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE * f = std::fopen(path, "r");
        if (!f) break;
        if (std::fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        std::fclose(f);
        if (cap[n] > maxCap) maxCap = cap[n];
    }
    int big = 0;
    for (int i = 0; i < n; ++i) {
        if (maxCap > 0 && cap[i] * 10 >= maxCap * 9) {
            ++big;
        }
    }
    return big > 0 ? std::min(big, 4) : 1;
}

struct TinyAsrHandle {
    tinyasr_models * models = nullptr;
    TinylidModel * lid = nullptr;
    std::vector<std::string> modelLangs;
    std::string candidatesCsv;
    std::string configuredLang; // "" or "auto" means auto-detect via tinylid
    std::string resolvedLang;
    float resolvedLangProb = 0.0f;
    uint32_t beamWidth = 4;
    tinyasr_session * session = nullptr;
    std::vector<float> lidBuffer;
    std::mutex mu;

    ~TinyAsrHandle() {
        if (session) {
            tinyasr_session_free(session);
            session = nullptr;
        }
        if (lid) {
            tinylid_free(lid);
            lid = nullptr;
        }
        if (models) {
            tinyasr_free(models);
            models = nullptr;
        }
    }

    std::string matchSupportedLang(const std::string & requested) const {
        if (requested.empty()) return "";
        const std::string reqLower = toLowerAscii(requested);
        if (reqLower == "auto") return "";
        for (const auto & code : modelLangs) {
            if (toLowerAscii(code) == reqLower) return code;
        }
        // Match base language tag (e.g. "uz" -> "uz-Latn", "en-US" -> "en")
        const size_t dash = reqLower.find('-');
        const std::string base = dash == std::string::npos ? reqLower : reqLower.substr(0, dash);
        for (const auto & code : modelLangs) {
            const std::string cLower = toLowerAscii(code);
            if (cLower == base) return code;
            const size_t cDash = cLower.find('-');
            if (cDash != std::string::npos && cLower.substr(0, cDash) == base) return code;
        }
        return "";
    }

    std::string resolveLanguageLocked(const float * pcm, size_t n, const std::string & explicitOrAuto, float * outProb) {
        if (outProb) *outProb = 1.0f;
        const std::string matched = matchSupportedLang(explicitOrAuto);
        if (!matched.empty()) {
            // Explicit language bypasses tinylid completely.
            return matched;
        }
        if (!explicitOrAuto.empty() && toLowerAscii(explicitOrAuto) != "auto") {
            LOGW("Requested language '%s' is not in loaded pack (%s); falling back to tinylid/default",
                 explicitOrAuto.c_str(), candidatesCsv.c_str());
        }
        if (modelLangs.size() == 1) {
            return modelLangs[0];
        }
        if (lid && pcm && n > 0 && !candidatesCsv.empty()) {
            char langOut[32];
            std::memset(langOut, 0, sizeof(langOut));
            float p = 0.0f;
            const int32_t rc = tinylid_detect(lid, pcm, n, candidatesCsv.c_str(), langOut, sizeof(langOut), &p);
            if (rc == 1 && langOut[0] != '\0') {
                if (outProb) *outProb = p;
                LOGI("tinylid detected '%s' (p=%.3f) among [%s]", langOut, p, candidatesCsv.c_str());
                return std::string(langOut);
            }
            LOGW("tinylid returned %d (no speech or unmatched candidate); falling back to '%s'",
                 rc, modelLangs.empty() ? "en" : modelLangs[0].c_str());
        }
        if (outProb) *outProb = 0.0f;
        return modelLangs.empty() ? "en" : modelLangs[0];
    }

    void closeSessionLocked() {
        if (session) {
            tinyasr_session_free(session);
            session = nullptr;
        }
        lidBuffer.clear();
        resolvedLang.clear();
        resolvedLangProb = 0.0f;
    }

    bool ensureSessionLocked(const float * pcm, size_t n, std::string & errOut) {
        if (session) return true;
        if (!models) {
            errOut = "TinyASR model handle is not initialized";
            return false;
        }

        // If auto-detecting on a multi-language pack with tinylid, buffer up to ~1.5s if the first chunk is tiny.
        const bool needsLid = lid && modelLangs.size() > 1 && matchSupportedLang(configuredLang).empty();
        if (needsLid && pcm && n > 0) {
            const size_t kMinLidSamples = 16000; // 1.0 s of 16 kHz audio
            const size_t kMaxLidSamples = 16000 * 30;
            if (lidBuffer.size() < kMaxLidSamples) {
                const size_t copyCount = std::min(n, kMaxLidSamples - lidBuffer.size());
                lidBuffer.insert(lidBuffer.end(), pcm, pcm + copyCount);
            }
            if (lidBuffer.size() < kMinLidSamples) {
                // Keep accumulating until we have enough speech for tinylid, or finalize() flushes.
                return false;
            }
        }

        float prob = 1.0f;
        const float * detectPtr = lidBuffer.empty() ? pcm : lidBuffer.data();
        const size_t detectLen = lidBuffer.empty() ? n : lidBuffer.size();
        const std::string chosen = resolveLanguageLocked(detectPtr, detectLen, configuredLang, &prob);

        char err[512];
        std::memset(err, 0, sizeof(err));
        const uint32_t beam = beamWidth > 0 ? beamWidth : 4;
        session = tinyasr_session_new(models, chosen.c_str(), nullptr, beam, 0, err, sizeof(err));
        if (!session) {
            errOut = err[0] != '\0' ? std::string(err) : "tinyasr_session_new failed";
            LOGE("tinyasr_session_new(lang=%s, beam=%u) failed: %s", chosen.c_str(), beam, errOut.c_str());
            return false;
        }
        resolvedLang = chosen;
        resolvedLangProb = prob;
        LOGI("Opened TinyASR streaming session (lang=%s, p=%.2f, beam=%u)", chosen.c_str(), prob, beam);
        return true;
    }
};

std::string buildErrorJson(const std::string & msg) {
    return "{\"error\":\"" + jsonEscape(msg) + "\"}";
}

std::string buildEventsEnvelope(const std::string & lang, float langProb, const char * eventsJson) {
    std::string out = "{\"language\":\"" + jsonEscape(lang) + "\",\"language_prob\":";
    char numBuf[32];
    std::snprintf(numBuf, sizeof(numBuf), "%.4f", std::isfinite(langProb) ? langProb : 0.0f);
    out += numBuf;
    out += ",\"events\":";
    if (eventsJson && eventsJson[0] != '\0') {
        out += eventsJson;
    } else {
        out += "[]";
    }
    out += "}";
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeVersion(JNIEnv * /*env*/, jobject /*thiz*/) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jlong JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeInitEngine(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring modelPath,
    jstring vadPath,
    jstring parPath,
    jstring lidPath
) {
    const std::string modelStr = jstringToStd(env, modelPath);
    const std::string vadStr = jstringToStd(env, vadPath);
    const std::string parStr = jstringToStd(env, parPath);
    const std::string lidStr = jstringToStd(env, lidPath);

    if (modelStr.empty() || vadStr.empty()) {
        LOGE("nativeInitEngine called with empty modelPath or vadPath");
        return 0L;
    }

    char err[512];
    std::memset(err, 0, sizeof(err));
    const auto t0 = std::chrono::steady_clock::now();

    tinyasr_models * models = tinyasr_load_file(modelStr.c_str(), vadStr.c_str(), err, sizeof(err));
    if (!models) {
        LOGE("tinyasr_load_file failed (%s, %s): %s", modelStr.c_str(), vadStr.c_str(), err);
        return 0L;
    }

    const uint32_t threads = static_cast<uint32_t>(detectBigCoreCount());
    tinyasr_set_threads(models, threads);

    if (!parStr.empty()) {
        std::memset(err, 0, sizeof(err));
        if (tinyasr_set_para_file(models, parStr.c_str(), err, sizeof(err)) != 1) {
            LOGW("tinyasr_set_para_file failed (%s): %s (continuing without paragrapher)", parStr.c_str(), err);
        } else {
            LOGI("Loaded tinypar model: %s", parStr.c_str());
        }
    }

    TinylidModel * lid = nullptr;
    if (!lidStr.empty()) {
        std::vector<uint8_t> lidBytes;
        if (readFileBytes(lidStr, lidBytes)) {
            lid = tinylid_load(lidBytes.data(), lidBytes.size());
            if (lid) {
                tinylid_set_threads(lid, threads);
                std::vector<uint8_t> vadBytes;
                if (readFileBytes(vadStr, vadBytes)) {
                    if (tinylid_set_vad(lid, vadBytes.data(), vadBytes.size()) != 0) {
                        LOGW("tinylid_set_vad failed for %s", vadStr.c_str());
                    }
                }
                LOGI("Loaded tinylid model (%u languages): %s", tinylid_num_languages(lid), lidStr.c_str());
            } else {
                LOGW("tinylid_load failed for %s (continuing without auto-LID)", lidStr.c_str());
            }
        } else {
            LOGW("Could not read tinylid file %s", lidStr.c_str());
        }
    }

    auto * handle = new TinyAsrHandle();
    handle->models = models;
    handle->lid = lid;

    const uint32_t langCount = tinyasr_lang_count(models);
    for (uint32_t i = 0; i < langCount; ++i) {
        const char * code = tinyasr_lang(models, i);
        if (code && code[0] != '\0') {
            handle->modelLangs.emplace_back(code);
            if (!handle->candidatesCsv.empty()) handle->candidatesCsv.push_back(',');
            handle->candidatesCsv += code;
        }
    }

    const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t0
    ).count();
    LOGI("Initialized TinyASR v%u (chunk=%ums, threads=%u, langs=[%s]) in %lldms",
         tinyasr_version(), tinyasr_chunk_ms(models), threads,
         handle->candidatesCsv.c_str(), static_cast<long long>(elapsedMs));

    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jstring JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeSupportedLanguages(JNIEnv * env, jobject /*thiz*/, jlong handlePtr) {
    auto * handle = reinterpret_cast<TinyAsrHandle *>(handlePtr);
    if (!handle) return utf8ToJString(env, "");
    std::lock_guard<std::mutex> lock(handle->mu);
    return utf8ToJString(env, handle->candidatesCsv.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeConfigureSession(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong handlePtr,
    jstring language,
    jint beamWidth
) {
    auto * handle = reinterpret_cast<TinyAsrHandle *>(handlePtr);
    if (!handle || !handle->models) {
        return utf8ToJString(env, buildErrorJson("TinyASR engine is not initialized").c_str());
    }
    std::lock_guard<std::mutex> lock(handle->mu);
    handle->closeSessionLocked();
    handle->configuredLang = jstringToStd(env, language);
    handle->beamWidth = beamWidth > 0 ? static_cast<uint32_t>(beamWidth) : 4u;
    return utf8ToJString(env, "{\"ok\":true}");
}

JNIEXPORT jstring JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeFeedPcm(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong handlePtr,
    jfloatArray pcm16kFloatArray
) {
    auto * handle = reinterpret_cast<TinyAsrHandle *>(handlePtr);
    if (!handle || !handle->models) {
        return utf8ToJString(env, buildErrorJson("TinyASR engine is not initialized").c_str());
    }
    if (!pcm16kFloatArray) {
        return utf8ToJString(env, buildEventsEnvelope(handle->resolvedLang, handle->resolvedLangProb, "[]").c_str());
    }

    const jsize nSamples = env->GetArrayLength(pcm16kFloatArray);
    if (nSamples <= 0) {
        return utf8ToJString(env, buildEventsEnvelope(handle->resolvedLang, handle->resolvedLangProb, "[]").c_str());
    }

    jfloat * samples = env->GetFloatArrayElements(pcm16kFloatArray, nullptr);
    if (!samples) {
        return utf8ToJString(env, buildErrorJson("Failed to lock PCM float array").c_str());
    }

    std::string resultJson;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        std::string err;
        const bool hadSession = handle->session != nullptr;
        if (!handle->ensureSessionLocked(samples, static_cast<size_t>(nSamples), err)) {
            if (!err.empty()) {
                resultJson = buildErrorJson(err);
            } else {
                // Buffering initial samples for tinylid before opening session.
                resultJson = buildEventsEnvelope("auto", 0.0f, "[]");
            }
        } else {
            const char * eventsJson = nullptr;
            if (!hadSession && !handle->lidBuffer.empty()) {
                eventsJson = tinyasr_session_push(handle->session, handle->lidBuffer.data(), handle->lidBuffer.size());
                handle->lidBuffer.clear();
            } else {
                eventsJson = tinyasr_session_push(handle->session, samples, static_cast<size_t>(nSamples));
            }
            resultJson = buildEventsEnvelope(handle->resolvedLang, handle->resolvedLangProb, eventsJson);
        }
    }

    env->ReleaseFloatArrayElements(pcm16kFloatArray, samples, JNI_ABORT);
    return utf8ToJString(env, resultJson.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeFinalize(JNIEnv * env, jobject /*thiz*/, jlong handlePtr) {
    auto * handle = reinterpret_cast<TinyAsrHandle *>(handlePtr);
    if (!handle || !handle->models) {
        return utf8ToJString(env, buildErrorJson("TinyASR engine is not initialized").c_str());
    }

    std::string resultJson;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        if (!handle->session && !handle->lidBuffer.empty()) {
            // Short utterance shorter than 1.0 s LID buffer: detect now and run session.
            float prob = 1.0f;
            const std::string chosen = handle->resolveLanguageLocked(
                handle->lidBuffer.data(), handle->lidBuffer.size(), handle->configuredLang, &prob
            );
            char err[512];
            std::memset(err, 0, sizeof(err));
            handle->session = tinyasr_session_new(
                handle->models, chosen.c_str(), nullptr,
                handle->beamWidth > 0 ? handle->beamWidth : 4u, 0, err, sizeof(err)
            );
            if (!handle->session) {
                const std::string msg = err[0] != '\0' ? std::string(err) : "tinyasr_session_new failed on finalize";
                handle->closeSessionLocked();
                return utf8ToJString(env, buildErrorJson(msg).c_str());
            }
            handle->resolvedLang = chosen;
            handle->resolvedLangProb = prob;
            // Push buffered audio before finalizing.
            (void) tinyasr_session_push(handle->session, handle->lidBuffer.data(), handle->lidBuffer.size());
            handle->lidBuffer.clear();
        }

        if (!handle->session) {
            resultJson = buildEventsEnvelope(handle->resolvedLang.empty() ? "auto" : handle->resolvedLang,
                                             handle->resolvedLangProb, "[]");
        } else {
            const char * eventsJson = tinyasr_session_finish(handle->session);
            resultJson = buildEventsEnvelope(handle->resolvedLang, handle->resolvedLangProb, eventsJson);
            handle->closeSessionLocked();
        }
    }

    return utf8ToJString(env, resultJson.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeTranscribeFile(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong handlePtr,
    jfloatArray pcm16kFloatArray,
    jstring language,
    jint beamWidth
) {
    auto * handle = reinterpret_cast<TinyAsrHandle *>(handlePtr);
    if (!handle || !handle->models) {
        return utf8ToJString(env, buildErrorJson("TinyASR engine is not initialized").c_str());
    }
    if (!pcm16kFloatArray) {
        return utf8ToJString(env, "{\"language\":\"auto\",\"language_prob\":0.0,\"chunks\":[]}");
    }
    const jsize nSamples = env->GetArrayLength(pcm16kFloatArray);
    if (nSamples <= 0) {
        return utf8ToJString(env, "{\"language\":\"auto\",\"language_prob\":0.0,\"chunks\":[]}");
    }

    const std::string reqLang = jstringToStd(env, language);
    const uint32_t beam = beamWidth > 0 ? static_cast<uint32_t>(beamWidth) : 4u;

    jfloat * samples = env->GetFloatArrayElements(pcm16kFloatArray, nullptr);
    if (!samples) {
        return utf8ToJString(env, buildErrorJson("Failed to lock PCM float array").c_str());
    }

    std::string outJson;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        const auto t0 = std::chrono::steady_clock::now();
        float prob = 1.0f;
        const std::string chosen = handle->resolveLanguageLocked(
            samples, static_cast<size_t>(nSamples), reqLang, &prob
        );

        char err[512];
        std::memset(err, 0, sizeof(err));
        tinyasr_file * f = tinyasr_file_new(handle->models, chosen.c_str(), beam, err, sizeof(err));
        if (!f) {
            env->ReleaseFloatArrayElements(pcm16kFloatArray, samples, JNI_ABORT);
            const std::string msg = err[0] != '\0' ? std::string(err) : "tinyasr_file_new failed";
            LOGE("tinyasr_file_new(lang=%s, beam=%u) failed: %s", chosen.c_str(), beam, msg.c_str());
            return utf8ToJString(env, buildErrorJson(msg).c_str());
        }

        outJson = "{\"language\":\"" + jsonEscape(chosen) + "\",\"language_prob\":";
        char numBuf[32];
        std::snprintf(numBuf, sizeof(numBuf), "%.4f", std::isfinite(prob) ? prob : 0.0f);
        outJson += numBuf;
        outJson += ",\"chunks\":[";

        bool firstChunk = true;
        auto drain = [&]() {
            while (const char * piece = tinyasr_file_next(f)) {
                if (piece[0] == '\0') continue;
                if (!firstChunk) outJson.push_back(',');
                outJson += piece;
                firstChunk = false;
            }
        };

        const size_t kStep = 48000; // 3.0 s sliding feed chunks
        size_t offset = 0;
        const size_t total = static_cast<size_t>(nSamples);
        while (offset < total) {
            const size_t count = std::min(kStep, total - offset);
            tinyasr_file_push(f, samples + offset, count);
            drain();
            offset += count;
        }
        tinyasr_file_finish(f);
        drain();
        tinyasr_file_free(f);

        outJson += "]}";

        const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - t0
        ).count();
        const double durSec = static_cast<double>(nSamples) / 16000.0;
        LOGI("TinyASR Pass-2 decoded %.2fs in %lldms (RTF=%.2fx, lang=%s, beam=%u)",
             durSec, static_cast<long long>(elapsedMs),
             durSec > 0.01 ? (elapsedMs / 1000.0) / durSec : 0.0,
             chosen.c_str(), beam);
    }

    env->ReleaseFloatArrayElements(pcm16kFloatArray, samples, JNI_ABORT);
    return utf8ToJString(env, outJson.c_str());
}

JNIEXPORT void JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeRelease(JNIEnv * /*env*/, jobject /*thiz*/, jlong handlePtr) {
    auto * handle = reinterpret_cast<TinyAsrHandle *>(handlePtr);
    if (handle) {
        LOGI("Releasing TinyASR handle");
        delete handle;
    }
}

namespace {
struct TinyLidHandle {
    TinylidModel * lid = nullptr;
    std::mutex mu;

    ~TinyLidHandle() {
        if (lid) {
            tinylid_free(lid);
            lid = nullptr;
        }
    }
};
} // namespace

JNIEXPORT jlong JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeInitLid(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring lidPath,
    jstring vadPath
) {
    const std::string lidStr = jstringToStd(env, lidPath);
    const std::string vadStr = jstringToStd(env, vadPath);
    if (lidStr.empty()) {
        LOGE("nativeInitLid called with empty lidPath");
        return 0L;
    }

    std::vector<uint8_t> lidBytes;
    if (!readFileBytes(lidStr, lidBytes)) {
        LOGE("nativeInitLid could not read %s", lidStr.c_str());
        return 0L;
    }

    TinylidModel * lid = tinylid_load(lidBytes.data(), lidBytes.size());
    if (!lid) {
        LOGE("tinylid_load failed for %s", lidStr.c_str());
        return 0L;
    }

    const uint32_t threads = static_cast<uint32_t>(detectBigCoreCount());
    tinylid_set_threads(lid, threads);

    if (!vadStr.empty()) {
        std::vector<uint8_t> vadBytes;
        if (readFileBytes(vadStr, vadBytes)) {
            if (tinylid_set_vad(lid, vadBytes.data(), vadBytes.size()) != 0) {
                LOGW("tinylid_set_vad failed for standalone LID (%s)", vadStr.c_str());
            }
        } else {
            LOGW("Standalone LID could not read VAD file %s", vadStr.c_str());
        }
    }

    auto * handle = new TinyLidHandle();
    handle->lid = lid;
    LOGI("Initialized standalone TinyLID (%u languages, threads=%u): %s",
         tinylid_num_languages(lid), threads, lidStr.c_str());
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jstring JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeDetectLanguage(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong lidHandlePtr,
    jfloatArray pcm16kFloatArray,
    jstring candidatesCsv
) {
    auto * handle = reinterpret_cast<TinyLidHandle *>(lidHandlePtr);
    if (!handle || !handle->lid || !pcm16kFloatArray) {
        return utf8ToJString(env, "{\"detected\":false,\"language\":\"\",\"prob\":0.0}");
    }
    const jsize nSamples = env->GetArrayLength(pcm16kFloatArray);
    if (nSamples <= 0) {
        return utf8ToJString(env, "{\"detected\":false,\"language\":\"\",\"prob\":0.0}");
    }

    const std::string cands = jstringToStd(env, candidatesCsv);
    const char * candsPtr = cands.empty() ? nullptr : cands.c_str();

    jfloat * samples = env->GetFloatArrayElements(pcm16kFloatArray, nullptr);
    if (!samples) {
        return utf8ToJString(env, "{\"detected\":false,\"language\":\"\",\"prob\":0.0}");
    }

    char langOut[32];
    std::memset(langOut, 0, sizeof(langOut));
    float prob = 0.0f;
    int32_t rc = 0;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        rc = tinylid_detect(
            handle->lid,
            samples,
            static_cast<size_t>(nSamples),
            candsPtr,
            langOut,
            sizeof(langOut),
            &prob
        );
    }
    env->ReleaseFloatArrayElements(pcm16kFloatArray, samples, JNI_ABORT);

    if (rc == 1 && langOut[0] != '\0') {
        char numBuf[32];
        std::snprintf(numBuf, sizeof(numBuf), "%.4f", std::isfinite(prob) ? prob : 0.0f);
        const std::string json = std::string("{\"detected\":true,\"language\":\"") +
            jsonEscape(langOut) + "\",\"prob\":" + numBuf + "}";
        LOGI("Standalone TinyLID detected '%s' (p=%s) among [%s]",
             langOut, numBuf, cands.c_str());
        return utf8ToJString(env, json.c_str());
    }
    return utf8ToJString(env, "{\"detected\":false,\"language\":\"\",\"prob\":0.0}");
}

JNIEXPORT void JNICALL
Java_com_uoai_asr_runtime_TinyAsrNative_nativeReleaseLid(JNIEnv * /*env*/, jobject /*thiz*/, jlong lidHandlePtr) {
    auto * handle = reinterpret_cast<TinyLidHandle *>(lidHandlePtr);
    if (handle) {
        LOGI("Releasing standalone TinyLID handle");
        delete handle;
    }
}

} // extern "C"
