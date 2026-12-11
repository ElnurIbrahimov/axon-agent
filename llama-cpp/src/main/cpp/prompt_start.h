// Saved prompt starts: what a model made of the part of a prompt every chat of an assistant shares,
// written to a file once and loaded by the next chat that starts the same way (Kotlin's
// PromptStarts decides which file and when). No JNI here, so a host build can test it as it is.
#pragma once

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <exception>
#include <list>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "common.h"
#include "chat.h"

namespace prompt_start {

// A 64-bit checksum in the manner of XXH64's main loop: four lanes over 32-byte stripes, so it
// keeps up with the storage it reads. It tells a damaged or cut file, or another run of tokens,
// from the one it was taken of; it is no defence against anyone forging one.
class Checksum {
public:
    void update(const uint8_t *data, size_t size) {
        total_ += size;
        if (held_ > 0) {
            const size_t take = std::min(size, sizeof(stripe_) - held_);
            std::memcpy(stripe_ + held_, data, take);
            held_ += take;
            data += take;
            size -= take;
            if (held_ < sizeof(stripe_)) {
                return;
            }
            mix(stripe_);
            held_ = 0;
        }
        for (; size >= sizeof(stripe_); data += sizeof(stripe_), size -= sizeof(stripe_)) {
            mix(data);
        }
        std::memcpy(stripe_, data, size);
        held_ = size;
    }

    uint64_t digest() const {
        uint64_t h = rotl(lanes_[0], 1) + rotl(lanes_[1], 7) + rotl(lanes_[2], 12) + rotl(lanes_[3], 18);
        h ^= total_ * P5;
        for (size_t i = 0; i < held_; ++i) {
            h = rotl(h ^ (stripe_[i] * P5), 11) * P1;
        }
        h ^= h >> 33;
        h *= P2;
        h ^= h >> 29;
        h *= P3;
        h ^= h >> 32;
        return h;
    }

private:
    static constexpr uint64_t P1 = 0x9E3779B185EBCA87ULL;
    static constexpr uint64_t P2 = 0xC2B2AE3D27D4EB4FULL;
    static constexpr uint64_t P3 = 0x165667B19E3779F9ULL;
    static constexpr uint64_t P5 = 0x27D4EB2F165667C5ULL;

    static uint64_t rotl(uint64_t x, int r) { return (x << r) | (x >> (64 - r)); }

    void mix(const uint8_t *stripe) {
        for (int lane = 0; lane < 4; ++lane) {
            uint64_t word;
            std::memcpy(&word, stripe + 8 * lane, sizeof(word));
            lanes_[lane] = rotl(lanes_[lane] + word * P2, 31) * P1;
        }
    }

    uint64_t lanes_[4] = {P1 + P2, P2, 0, 0 - P1};
    uint8_t  stripe_[32] = {};
    size_t   held_  = 0;
    uint64_t total_ = 0;
};

// The first n of tokens as a saved start's key reads them: their checksum in hex.
inline std::string startHashOf(const std::vector<llama_token> &tokens, size_t n) {
    Checksum sum;
    sum.update(reinterpret_cast<const uint8_t *>(tokens.data()), n * sizeof(llama_token));
    char hex[17];
    std::snprintf(hex, sizeof(hex), "%016llx", static_cast<unsigned long long>(sum.digest()));
    return hex;
}

// The probe prompts sharedStartOf rendered last, by the model's vocabulary and what they were
// rendered from. Each costs a template render with its tool grammar and a tokenization, and a
// conversation's turns, like the few tries of one turn a fit makes, all render the same probe.
class ProbeMemo {
public:
    bool find(const llama_vocab *vocab, uint64_t key, std::vector<llama_token> &out) {
        std::lock_guard<std::mutex> lock(mutex_);
        for (auto it = entries_.begin(); it != entries_.end(); ++it) {
            if (it->vocab == vocab && it->key == key) {
                entries_.splice(entries_.end(), entries_, it);
                out = entries_.back().tokens;
                return true;
            }
        }
        return false;
    }

    void put(const llama_vocab *vocab, uint64_t key, std::vector<llama_token> tokens) {
        std::lock_guard<std::mutex> lock(mutex_);
        entries_.push_back({vocab, key, std::move(tokens)});
        while (entries_.size() > MAX_ENTRIES) {
            entries_.pop_front();
        }
    }

    // Drops the probes of the model whose vocabulary vocab is, before that model is freed.
    void forget(const llama_vocab *vocab) {
        std::lock_guard<std::mutex> lock(mutex_);
        entries_.remove_if([vocab](const Entry &entry) { return entry.vocab == vocab; });
    }

private:
    struct Entry {
        const llama_vocab       *vocab;
        uint64_t                 key;
        std::vector<llama_token> tokens;
    };
    static constexpr size_t MAX_ENTRIES = 4;
    std::mutex       mutex_;
    std::list<Entry> entries_;
};

inline ProbeMemo &probeMemo() {
    static ProbeMemo memo;
    return memo;
}

// What a probe is rendered from, as ProbeMemo keys it: its messages, its tools and every setting a
// template reads, the hour included for a template that writes the date.
inline uint64_t probeKeyOf(const common_chat_templates_inputs &probe) {
    std::string text = common_chat_msgs_to_json_oaicompat(probe.messages).dump();
    text += '\n';
    text += common_chat_tools_to_json_oaicompat(probe.tools).dump();
    for (const common_chat_tool &tool : probe.tools) {
        text += tool.defer_loading ? '1' : '0';
    }
    text += '\n' + probe.grammar + '\n' + probe.json_schema + '\n';
    for (const auto &item : probe.chat_template_kwargs) {
        text += item.first + '=' + item.second + '\n';
    }
    for (const std::string &name : probe.tool_choice.allowed) {
        text += name + '\n';
    }
    const long long hour = std::chrono::duration_cast<std::chrono::hours>(probe.now.time_since_epoch()).count();
    text += std::to_string(probe.add_generation_prompt) + std::to_string(static_cast<int>(probe.continue_final_message)) +
            std::to_string(probe.use_jinja) + std::to_string(static_cast<int>(probe.tool_choice.mode)) +
            std::to_string(probe.parallel_tool_calls) + std::to_string(static_cast<int>(probe.reasoning_format)) +
            std::to_string(probe.enable_thinking) + std::to_string(probe.add_bos) + std::to_string(probe.add_eos) +
            std::to_string(probe.force_pure_content) + '@' + std::to_string(hour);
    Checksum sum;
    sum.update(reinterpret_cast<const uint8_t *>(text.data()), text.size());
    return sum.digest();
}

// How many of tokens, the request's prompt as nativeGenerate tokenizes it (special tokens added and
// parsed), come before anything the first user message's text decides: the template's preamble, the
// system prompt, the tools and the first user message's opening, in whatever order the template
// puts them. Every chat of one assistant starts with those. Found by rendering the request up to its
// first user message, that message's text replaced by a probe that starts with another character,
// and comparing that prompt with the real one token by token: the message delimiters llama.cpp
// knows would miss a template it has none for. The comparison is with the real prompt, so a
// template that renders the start otherwise once more messages follow only makes the start shorter.
// The probe is kept for the next request rendered from the same (ProbeMemo). 0 when the request has
// no user message, or when the probe does not render (why says so).
inline int32_t sharedStartOf(const common_chat_templates *tmpls, const common_chat_templates_inputs &inputs,
                             const llama_vocab *vocab, const std::vector<llama_token> &tokens, std::string &why) {
    const auto first = std::find_if(inputs.messages.begin(), inputs.messages.end(),
                                    [](const common_chat_msg &message) { return message.role == "user"; });
    if (first == inputs.messages.end() || tokens.empty()) {
        return 0;
    }
    const std::string &text = first->content.empty() && !first->content_parts.empty()
            ? first->content_parts.front().text
            : first->content;
    common_chat_templates_inputs probe = inputs;
    probe.messages.resize(static_cast<size_t>(first - inputs.messages.begin()) + 1);
    common_chat_msg &user = probe.messages.back();
    user.content = !text.empty() && text[0] == '0' ? "1" : "0";
    user.content_parts.clear();
    std::vector<llama_token> probed;
    try {
        const uint64_t key = probeKeyOf(probe);
        if (!probeMemo().find(vocab, key, probed)) {
            probed = common_tokenize(vocab, common_chat_templates_apply(tmpls, probe).prompt.str(), true, true);
            probeMemo().put(vocab, key, probed);
        }
    } catch (const std::exception &e) {
        why = std::string("the probe did not render: ") + e.what();
        return 0;
    }
    const size_t n = std::min(tokens.size(), probed.size());
    size_t shared = 0;
    while (shared < n && tokens[shared] == probed[shared]) {
        ++shared;
    }
    // The text always follows, so a start as long as the prompt is no start.
    return shared < tokens.size() ? static_cast<int32_t>(shared) : 0;
}

// A saved start ends with this, after what llama_state_seq_save_file wrote, which
// llama_state_seq_load_file reads up to and no further: the length of that part, its checksum, and
// a mark. The file is checked against it before llama.cpp reads a byte, so a cut or damaged file
// never reaches llama.cpp's own reader, which trusts the sizes it reads.
struct Trailer {
    uint64_t payload  = 0;
    uint64_t checksum = 0;
    uint64_t magic    = 0;
};
constexpr uint64_t TRAILER_MAGIC = 0x3154524154535841ULL;  // "AXSTART1"

inline bool seekTo(std::FILE *file, int64_t offset, int origin) {
#ifdef _WIN32
    return _fseeki64(file, offset, origin) == 0;
#else
    return fseeko(file, static_cast<off_t>(offset), origin) == 0;
#endif
}

inline int64_t positionOf(std::FILE *file) {
#ifdef _WIN32
    return _ftelli64(file);
#else
    return static_cast<int64_t>(ftello(file));
#endif
}

// Checksums the first size bytes of file. False when they cannot all be read.
inline bool checksumOf(std::FILE *file, uint64_t size, uint64_t &out) {
    if (!seekTo(file, 0, SEEK_SET)) {
        return false;
    }
    std::vector<uint8_t> buffer(1 << 20);
    Checksum sum;
    while (size > 0) {
        const size_t want = static_cast<size_t>(std::min<uint64_t>(size, buffer.size()));
        if (std::fread(buffer.data(), 1, want, file) != want) {
            return false;
        }
        sum.update(buffer.data(), want);
        size -= want;
    }
    out = sum.digest();
    return true;
}

// Whether the file at path is a saved start whole as it was written: its trailer, its length and
// its checksum. why says what is wrong when it is not.
inline bool fileIntact(const std::string &path, std::string &why) {
    std::FILE *file = std::fopen(path.c_str(), "rb");
    if (file == nullptr) {
        why = "it cannot be opened";
        return false;
    }
    bool intact = false;
    Trailer trailer;
    uint64_t sum = 0;
    const int64_t size = seekTo(file, 0, SEEK_END) ? positionOf(file) : -1;
    if (size < 0) {
        why = "its size cannot be read";
    } else if (size < static_cast<int64_t>(sizeof(trailer))) {
        why = "it is shorter than its trailer";
    } else if (!seekTo(file, size - static_cast<int64_t>(sizeof(trailer)), SEEK_SET) ||
               std::fread(&trailer, sizeof(trailer), 1, file) != 1) {
        why = "its trailer cannot be read";
    } else if (trailer.magic != TRAILER_MAGIC) {
        why = "it has no trailer";
    } else if (trailer.payload != static_cast<uint64_t>(size) - sizeof(trailer)) {
        why = "it is not as long as its trailer says";
    } else if (!checksumOf(file, trailer.payload, sum)) {
        why = "it cannot be read whole";
    } else if (sum != trailer.checksum) {
        why = "its checksum does not match";
    } else {
        intact = true;
    }
    std::fclose(file);
    return intact;
}

// Appends the trailer to the payload bytes llama_state_seq_save_file wrote to path.
inline bool sealFile(const std::string &path, uint64_t payload, std::string &why) {
    std::FILE *file = std::fopen(path.c_str(), "r+b");
    if (file == nullptr) {
        why = "it cannot be opened again";
        return false;
    }
    Trailer trailer;
    trailer.payload = payload;
    trailer.magic   = TRAILER_MAGIC;
    bool sealed = false;
    if (!checksumOf(file, payload, trailer.checksum)) {
        why = "it cannot be read back";
    } else if (!seekTo(file, static_cast<int64_t>(payload), SEEK_SET) ||
               std::fwrite(&trailer, sizeof(trailer), 1, file) != 1) {
        why = "its trailer cannot be written";
    } else {
        sealed = true;
    }
    if (std::fclose(file) != 0 && sealed) {
        why = "it cannot be closed";
        sealed = false;
    }
    return sealed;
}

// Loads the start at path, which fileIntact passed, into sequence 0 of ctx, cleared first: the first
// n of tokens, as a prompt that starts the same way left them. Held to n tokens that must be the
// prompt's own, in positions 0 to n - 1. False, with the cache cleared again, when any of that
// fails; why says which.
inline bool loadState(llama_context *ctx, const std::string &path, const std::vector<llama_token> &tokens,
                      int32_t n, std::string &why) {
    llama_memory_t mem = llama_get_memory(ctx);
    llama_memory_clear(mem, /*data*/ true);
    std::vector<llama_token> saved(static_cast<size_t>(n));
    size_t count = 0;
    const size_t read = llama_state_seq_load_file(ctx, path.c_str(), 0, saved.data(), saved.size(), &count);
    bool loaded = false;
    if (read == 0) {
        why = "llama.cpp did not load it";
    } else if (count != static_cast<size_t>(n)) {
        why = "it holds " + std::to_string(count) + " tokens, not " + std::to_string(n);
    } else if (tokens.size() < saved.size() || !std::equal(saved.begin(), saved.end(), tokens.begin())) {
        why = "its tokens are not this prompt's";
    } else if (llama_memory_seq_pos_max(mem, 0) != n - 1) {
        why = "it ends at position " + std::to_string(llama_memory_seq_pos_max(mem, 0)) + ", not " + std::to_string(n - 1);
    } else {
        loaded = true;
    }
    if (!loaded) {
        llama_memory_clear(mem, /*data*/ true);
    }
    return loaded;
}

// Saves what sequence 0 of ctx holds now, the first n of tokens read, as the start at path: written
// beside it first and renamed into place once sealed, so a file under that name is always whole. One
// that would take more than maxBytes is not written. bytes is the file's size, or what it would have
// taken. False when it was not saved; why says why.
inline bool saveState(llama_context *ctx, const std::string &path, const std::vector<llama_token> &tokens,
                      int32_t n, int64_t maxBytes, int64_t &bytes, std::string &why) {
    const size_t state = llama_state_seq_get_size(ctx, 0);
    const uint64_t header = sizeof(uint32_t) * 3 + sizeof(llama_token) * static_cast<uint64_t>(n);
    bytes = static_cast<int64_t>(header + state + sizeof(Trailer));
    if (state == 0) {
        why = "the state could not be measured";
        return false;
    }
    if (bytes > maxBytes) {
        why = "it would take " + std::to_string(bytes) + " bytes, over the " + std::to_string(maxBytes) + " it may";
        return false;
    }
    const std::string temporary = path + ".tmp";
    const size_t written = llama_state_seq_save_file(ctx, temporary.c_str(), 0, tokens.data(), static_cast<size_t>(n));
    if (written == 0) {
        why = "llama.cpp did not write it";
    } else if (!sealFile(temporary, written, why)) {
        // why says it
    } else {
        // A start saved before under this name (one that did not load) gives way.
        std::remove(path.c_str());
        if (std::rename(temporary.c_str(), path.c_str()) != 0) {
            why = "it cannot be renamed into place";
        } else {
            bytes = static_cast<int64_t>(written + sizeof(Trailer));
            return true;
        }
    }
    std::remove(temporary.c_str());
    return false;
}

}  // namespace prompt_start
