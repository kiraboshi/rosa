#include "neuron_capture.h"
#include "neuron_lab.h"
#include "nlohmann/json.hpp"
#include <jni.h>

namespace mobiinfer {

static std::mutex session_mutex;
static std::weak_ptr<NeuronCapture> current;

void attach_neuron_capture(llama_context * ctx) {
    if (!ctx) {
        return;
    }
    std::lock_guard<std::mutex> lock(session_mutex);
    static int64_t sequence = 0;
    auto capture = std::make_shared<NeuronCapture>(++sequence);
    llama_set_graph_observer(ctx, capture);
    current = capture;
}

static std::shared_ptr<NeuronCapture> active_capture() {
    std::lock_guard<std::mutex> lock(session_mutex);
    return current.lock();
}

} // namespace mobiinfer

extern "C" JNIEXPORT jlong JNICALL
Java_com_mobiinfer_demo_monitor_NeuronProbe_nativeSession(JNIEnv *, jobject) {
    auto capture = mobiinfer::active_capture();
    return capture ? capture->session : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mobiinfer_demo_monitor_NeuronProbe_arm(JNIEnv *, jobject, jlong session, jboolean enabled) {
    auto capture = mobiinfer::active_capture();
    if (!capture || session != capture->session) {
        return JNI_FALSE;
    }
    capture->arm(enabled);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_mobiinfer_demo_monitor_NeuronProbe_take(JNIEnv * env, jobject, jlong session) {
    auto capture = mobiinfer::active_capture();
    if (!capture || session != capture->session) {
        return nullptr;
    }
    auto values = capture->take();
    if (!values) {
        return nullptr;
    }
    auto array = env->NewFloatArray(static_cast<jsize>(values->size()));
    if (array && !values->empty()) {
        env->SetFloatArrayRegion(array, 0, static_cast<jsize>(values->size()), values->data());
    }
    return array;
}

namespace {

using namespace mobiinfer::lab;
using json = nlohmann::json;

std::string compare(llama_model * model, const std::vector<llama_token> & tokens, const std::vector<Edit> & edits) {
    const auto base = Pass(edits, false).run(model, tokens);
    const auto test = Pass(edits, true).run(model, tokens);
    json out = {{"base", base.continuation}, {"test", test.continuation},
                {"hits", json::array()}, {"layers", json::array()}};
    for (size_t i = 0; i < edits.size(); ++i) {
        const auto & h = test.hits[i];
        if (edits[i].slot >= 0 && h.expert != base.hits[i].expert) throw std::runtime_error("route");
        out["hits"].push_back({base.hits[i].before, h.before, h.after, h.expert});
    }
    for (const auto & entry : base.layers) {
        const auto & a = entry.second;
        const auto & b = test.layers.at(entry.first);
        if (a.size() != b.size()) throw std::runtime_error("decode");
        double squares = 0;
        for (size_t i = 0; i < a.size(); ++i) {
            const double d = double(a[i]) - b[i];
            squares += d * d;
        }
        if (std::isfinite(squares)) out["layers"].push_back({entry.first, std::sqrt(squares / a.size())});
    }
    const auto & a = base.probabilities;
    const auto & b = test.probabilities;
    double distance = 0;
    std::vector<int> ids(a.size());
    for (size_t i = 0; i < ids.size(); ++i) {
        ids[i] = i;
        distance += std::abs(a[i] - b[i]);
    }
    out["distance"] = distance / 2;
    // Always include both winning tokens, followed by the largest probability shifts.
    const int first = std::max_element(a.begin(), a.end()) - a.begin();
    const int second = std::max_element(b.begin(), b.end()) - b.begin();
    std::vector<int> chosen{first};
    if (first != second) chosen.push_back(second);
    std::partial_sort(ids.begin(), ids.begin() + std::min<size_t>(6, ids.size()), ids.end(),
                      [&](int i, int j) { return std::abs(a[i] - b[i]) > std::abs(a[j] - b[j]); });
    for (int i : ids) {
        if (chosen.size() >= 6) break;
        if (i != first && i != second) chosen.push_back(i);
    }
    for (int i : chosen) {
        out["tokens"].push_back({i, piece(llama_model_get_vocab(model), i), a[i], b[i]});
    }
    return out.dump(-1, ' ', false, json::error_handler_t::replace);
}

} // namespace

// UTF-8 bytes preserve embedded NULs and supplementary characters across JNI.
// An empty edit list requests a fresh prompt snapshot for the neuron picker.
extern "C" JNIEXPORT jobject JNICALL
Java_com_mobiinfer_demo_monitor_NeuronProbe_nativeLab(
        JNIEnv * env, jobject, jlong session, jbyteArray text, jintArray changes) {
    try {
        const auto capture = mobiinfer::active_capture();
        auto * model = mobiinfer::neuron_lab_model();
        if (!capture || capture->session != session || !model) throw std::runtime_error("unavailable");
        const int size = env->GetArrayLength(text);
        if (size <= 0 || size > 4096) throw std::runtime_error("prompt");
        std::string prompt(size, '\0');
        env->GetByteArrayRegion(text, 0, size, reinterpret_cast<jbyte *>(prompt.data()));
        const auto tokens = tokenize(model, prompt);
        const int n = env->GetArrayLength(changes);
        if (!n) {
            const auto data = inspect(model, tokens);
            auto result = env->NewFloatArray(data.size());
            if (result) env->SetFloatArrayRegion(result, 0, data.size(), data.data());
            return result;
        }
        if (n > 32 || n % 4) throw std::runtime_error("edit");
        jint raw[32];
        env->GetIntArrayRegion(changes, 0, n, raw);
        std::vector<Edit> edits;
        for (int i = 0; i < n; i += 4) {
            edits.push_back({raw[i], raw[i+1], raw[i+2], raw[i+3] / 2.0f});
        }
        const auto data = compare(model, tokens, edits);
        auto result = env->NewByteArray(data.size());
        if (result) env->SetByteArrayRegion(result, 0, data.size(), reinterpret_cast<const jbyte *>(data.data()));
        return result;
    } catch (const std::exception & e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return nullptr;
    }
}
