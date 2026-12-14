#include "parallel.h"

#include <atomic>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <vector>
#include <immintrin.h>

namespace irodori {

namespace {

thread_local bool t_in_parallel = false;

// Kohaku 1.8. A worker joins a generation only while there is work.
// Sleeping threads no longer hold up a short job that the caller finished.
// The pool stays asleep between requests.
class Pool {
public:
    ~Pool() {
        {
            std::lock_guard<std::mutex> lock(m_);
            stop_ = true;
        }
        wake_.notify_all();
        for (std::thread & t : threads_) t.join();
    }

    void run(int64_t n, int workers, void (*call)(void *, int64_t), void * ctx) {
        // One job at a time; another thread's job waits for it.
        std::lock_guard<std::mutex> job(job_);
        const int helpers = workers - 1;
        {
            std::lock_guard<std::mutex> lock(m_);
            while ((int) threads_.size() < helpers) threads_.emplace_back([this, id = (int) threads_.size()] { loop(id); });
            call_ = call;
            ctx_ = ctx;
            n_ = n;
            helpers_ = helpers;
            next_.store(0, std::memory_order_relaxed);
            generation_.fetch_add(1, std::memory_order_release);
        }
        wake_.notify_all();
        t_in_parallel = true;
        for (int64_t i; (i = next_.fetch_add(1, std::memory_order_relaxed)) < n;) call(ctx, i);
        t_in_parallel = false;
        std::unique_lock<std::mutex> lock(m_);
        // Close admission before inspecting active_. All workers holding
        // a pointer to this caller's stack must have joined under m_.
        helpers_ = 0;
        done_.wait(lock, [this] { return active_ == 0; });
    }

private:
    void loop(int id) {
        t_in_parallel = true;
        uint64_t seen = 0;
        std::unique_lock<std::mutex> lock(m_);
        for (;;) {
            wake_.wait(lock, [&] { return stop_ || generation_.load(std::memory_order_relaxed) != seen; });
            if (stop_) return;
            seen = generation_.load(std::memory_order_relaxed);
            if (id >= helpers_ || next_.load(std::memory_order_relaxed) >= n_) continue;
            ++active_;
            void (*call)(void *, int64_t) = call_;
            void * ctx = ctx_;
            const int64_t n = n_;
            lock.unlock();
            for (int64_t i; (i = next_.fetch_add(1, std::memory_order_relaxed)) < n;) call(ctx, i);
            lock.lock();
            if (--active_ == 0 && helpers_ == 0) done_.notify_one();
            // Many layers are just microseconds apart. Give the next one
            // a short chance to arrive before sleeping, even under Wine.
            lock.unlock();
            for (int i = 0; i < 96 && generation_.load(std::memory_order_relaxed) == seen; ++i)
                _mm_pause();
            lock.lock();
        }
    }

    std::mutex job_, m_;
    std::condition_variable wake_, done_;
    std::vector<std::thread> threads_;
    void (*call_)(void *, int64_t) = nullptr;
    void * ctx_ = nullptr;
    int64_t n_ = 0;
    int helpers_ = 0;
    bool stop_ = false;
    int active_ = 0;
    alignas(64) std::atomic<uint64_t> generation_{0};
    alignas(64) std::atomic<int64_t> next_{0};
};

Pool & pool() {
    static Pool p;
    return p;
}

}  // namespace

bool in_parallel() { return t_in_parallel; }

void run_parallel(int64_t n, int workers, void (*call)(void * ctx, int64_t i), void * ctx) { pool().run(n, workers, call, ctx); }

}  // namespace irodori
