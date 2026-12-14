// Kohaku Link 1.4. Report only actual phase boundaries on the worker's caller thread.
#pragma once
#include <functional>
#include <utility>

namespace irodori {
class SpeechProgress {
    using Sink = std::function<void(const char *, int, int)>;
    inline static thread_local const Sink * current_ = nullptr;
    Sink sink_;
    const Sink * previous_;
public:
    explicit SpeechProgress(Sink fn) : sink_(std::move(fn)), previous_(current_) { current_ = &sink_; }
    ~SpeechProgress() { current_ = previous_; }
    SpeechProgress(const SpeechProgress &) = delete;
    SpeechProgress & operator=(const SpeechProgress &) = delete;
    static void report(const char *stage, int step=0, int steps=0) {
        if (current_) (*current_)(stage,step,steps);
    }
};
}
