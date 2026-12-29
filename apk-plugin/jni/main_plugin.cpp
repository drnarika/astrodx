#include "arm64_hook.hpp"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AstroDXPlugin", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "AstroDXPlugin", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AstroDXPlugin", __VA_ARGS__)

namespace {

// --- Multi-Source Table (served by in-APK LocalSpaceServer on 127.0.0.1:8787) ---
struct ChartSource {
    const char* key;
    const char* label; // <= 11 ASCII chars so TMP_FontAsset displays with zero '...' truncation
    const char* url;
};

constexpr std::array<ChartSource, 5> kSources = {{
    {"majdata",  "Majdata.net", "http://127.0.0.1:8787/source/majdata"},
    {"saop",     "SAOP Charts", "http://127.0.0.1:8787/source/saop"},
    {"adxc",     "ADXC Comm",   "http://127.0.0.1:8787/source/adxc"},
    {"all",      "ALL Sources", "http://127.0.0.1:8787/source/all"},
    {"official", "Official",    "https://space.astrodx.com"},
}};

// --- JNI Bridge State ---
JavaVM* g_vm = nullptr;
jclass g_bridge_cls = nullptr;
jmethodID g_mid_start_adapter = nullptr;
jmethodID g_mid_prewarm = nullptr;
jmethodID g_mid_open_verify = nullptr;
jmethodID g_mid_show_toast = nullptr;
jmethodID g_mid_open_chart_detail = nullptr;
jmethodID g_mid_set_settings_overlay = nullptr;
jmethodID g_mid_set_space_disc_overlay = nullptr;

// --- IL2CPP Dynamic C API ---
using fn_domain_get = void* (*)();
using fn_domain_get_assemblies = void** (*)(void*, size_t*);
using fn_assembly_get_image = void* (*)(void*);
using fn_image_get_name = const char* (*)(void*);
using fn_class_from_name = void* (*)(void*, const char*, const char*);
using fn_class_get_parent = void* (*)(void*);
using fn_class_get_nested_types = void* (*)(void*, void**);
using fn_class_get_fields = void* (*)(void*, void**);
using fn_field_get_name = const char* (*)(void*);
using fn_field_get_type = void* (*)(void*);
using fn_class_get_name = const char* (*)(void*);
using fn_class_get_method = void* (*)(void*, const char*, int);
using fn_class_get_field = void* (*)(void*, const char*);
using fn_field_get_offset = uint32_t (*)(void*);
using fn_field_static_get_value = void (*)(void*, void*);
using fn_method_get_param = void* (*)(void*, uint32_t);
using fn_type_get_name = char* (*)(void*);
using fn_string_new = void* (*)(const char*);
using fn_runtime_invoke = void* (*)(void*, void*, void**, void**);
using fn_thread_attach = void* (*)(void*);
using fn_thread_detach = void (*)(void*);
using fn_object_get_class = void* (*)(void*);
using fn_class_get_type = void* (*)(void*);
using fn_type_get_object = void* (*)(void*);

struct Il2CppApi {
    fn_domain_get domain_get = nullptr;
    fn_domain_get_assemblies domain_get_assemblies = nullptr;
    fn_assembly_get_image assembly_get_image = nullptr;
    fn_image_get_name image_get_name = nullptr;
    fn_class_from_name class_from_name = nullptr;
    fn_class_get_parent class_get_parent = nullptr;
    fn_class_get_nested_types class_get_nested_types = nullptr;
    fn_class_get_fields class_get_fields = nullptr;
    fn_field_get_name field_get_name = nullptr;
    fn_field_get_type field_get_type = nullptr;
    fn_class_get_name class_get_name = nullptr;
    fn_class_get_method class_get_method = nullptr;
    fn_class_get_field class_get_field = nullptr;
    fn_field_get_offset field_get_offset = nullptr;
    fn_field_static_get_value field_static_get_value = nullptr;
    fn_method_get_param method_get_param = nullptr;
    fn_type_get_name type_get_name = nullptr;
    fn_string_new string_new = nullptr;
    fn_runtime_invoke runtime_invoke = nullptr;
    fn_thread_attach thread_attach = nullptr;
    fn_thread_detach thread_detach = nullptr;
    fn_object_get_class object_get_class = nullptr;
    fn_class_get_type class_get_type = nullptr;
    fn_type_get_object type_get_object = nullptr;
} g_il2cpp;

void* g_domain = nullptr;

// Resolved IL2CPP reflection handles
void* g_cls_action_button = nullptr;
void* g_cls_space_screen = nullptr;
void* g_cls_settings_screen = nullptr;
void* g_cls_lvl_disc = nullptr;
void* g_cls_pl_disc = nullptr;
void* g_cls_lvl_grid_item = nullptr;
void* g_cls_level_snapshot = nullptr;
void* g_cls_data_library = nullptr;
void* g_cls_level = nullptr;
void* g_cls_playlist = nullptr;
void* g_cls_home_screen = nullptr;
void* g_cls_lvl_select_screen = nullptr;
void* g_cls_navigation = nullptr;
void* g_fld_dl_levels_dir = nullptr;
void* g_mi_level_from_rel = nullptr;
void* g_mi_level_update = nullptr;
void* g_mi_level_get_diffs = nullptr;
void* g_mi_home_on_song_select = nullptr;
void* g_mi_lvl_select_select = nullptr;
void* g_mi_nav_pop = nullptr;
void* g_mi_settings_get_default = nullptr;
void* g_mi_settings_get_cred = nullptr;
void* g_mi_settings_get_judgement = nullptr;
void* g_mi_settings_get_songselect = nullptr;
void* g_mi_settings_save = nullptr;
void* g_mi_settings_screen_get_tab_idx = nullptr;
void* g_mi_settings_screen_on_tab_chg = nullptr;
void* g_mi_settings_list_reload = nullptr;
uint32_t g_off_settings_screen_listing = 0x0;
void* g_mi_judge_get_music_off = nullptr;
void* g_mi_judge_get_judge_off = nullptr;
void* g_mi_songselect_update_groupings = nullptr;
void* g_mi_snap_get_id = nullptr;
void* g_mi_dl_get_instance = nullptr;
void* g_mi_dl_get_playlists = nullptr;
void* g_mi_dl_get_level_metadata = nullptr;
void* g_mi_dl_install_level = nullptr;
void* g_mi_dl_delete_level = nullptr;
void* g_mi_dl_add_playlist = nullptr;
void* g_mi_dl_save = nullptr;
void* g_mi_pl_create_by_name = nullptr;
void* g_mi_pl_get_name = nullptr;
void* g_mi_pl_save = nullptr;
void* g_mi_sc_create = nullptr;
void* g_mi_sc_update_server = nullptr;
void* g_mi_find_objs = nullptr;
void* g_mi_comp_get_go = nullptr;
void* g_mi_comp_get_tr = nullptr;
void* g_mi_obj_get_name = nullptr;
void* g_mi_go_active_hier = nullptr;
void* g_mi_go_set_active = nullptr;
void* g_mi_tr_get_parent = nullptr;
void* g_mi_tr_child_count = nullptr;
void* g_mi_tr_get_child = nullptr;
void* g_mi_tr_get_local_scale = nullptr;
void* g_mi_tr_set_local_scale = nullptr;
void* g_mi_tmp_set_text = nullptr;
void* g_mi_input_set_text = nullptr;
void* g_mi_lvl_on_page_submit = nullptr;
void* g_mi_pl_on_page_submit = nullptr;
void* g_mi_lvl_on_process_query = nullptr;

uint32_t g_off_cred_sel_idx = 0x10;
uint32_t g_off_cred_servers = 0x18;
uint32_t g_off_sc_homepage = 0x38;
uint32_t g_off_sc_name = 0x48;
uint32_t g_off_sc_authenticated = 0x58;
uint32_t g_off_space_server_name_text = 0x38;
uint32_t g_off_space_server_cfg = 0x68;
uint32_t g_off_lvl_disc_page_input = 0x50;
uint32_t g_off_lvl_disc_page = 0x58;
uint32_t g_off_lvl_disc_max_page = 0x5c;
uint32_t g_off_pl_disc_page_input = 0x48;
uint32_t g_off_pl_disc_page = 0x58;
uint32_t g_off_pl_disc_max_page = 0x5c;
uint32_t g_off_pl_level_ids = 0x0;
uint32_t g_off_grid_item_snapshot = 0x0;

// Runtime source pool & active state
std::array<void*, kSources.size()> g_server_configs = {};
std::atomic<int> g_active_idx{0};
bool g_cred_synced = false;
bool g_last_settings_visible = false;
bool g_last_space_disc_visible = false;
bool g_next_arrow_flipped = false;
void* g_current_space_screen = nullptr;
std::atomic<int64_t> g_last_action_ms{0};
std::atomic<int32_t> g_pending_set_page{-1};
std::atomic<bool> g_pending_reload_discovery{false};
std::atomic<int32_t> g_pending_switch_source{-1};

// Live offset cache (seconds)
std::atomic<float> g_cached_music_offset{0.0f};
std::atomic<float> g_cached_judge_offset{0.0f};

// Map from LevelBrowserGridItem* -> LevelSnapshot.Id
std::mutex g_grid_map_mu;
std::unordered_map<void*, int32_t> g_grid_item_level_ids;

std::atomic<bool> g_need_refresh_groupings{false};

struct PlaylistAttachJob {
    std::string folder_name;
    std::string collection_name;
};
struct OffsetJob {
    float music_offset_sec;
    float judge_offset_sec;
};
struct JumpJob {
    std::string folder_name;
    std::string collection_name;
    int stage = 0;         // 0=pop space + push songselect, 1=wait for LevelSelectionScreen & Select(diff)
    int wait_frames = 0;
};
std::mutex g_job_mu;
std::vector<PlaylistAttachJob> g_playlist_jobs;
std::vector<OffsetJob> g_offset_jobs;
std::vector<JumpJob> g_jump_jobs;
JumpJob g_active_jump;
bool g_has_active_jump = false;

// Original trampolines (preserve all 4 pointer registers including hidden IL2CPP MethodInfo*!)
using fn_il2cpp_4 = void (*)(void*, void*, void*, void*);
using fn_il2cpp_ret_ptr = void* (*)(void*, void*);

fn_il2cpp_4 g_orig_es_update = nullptr;
fn_il2cpp_4 g_orig_action_btn_click = nullptr;
fn_il2cpp_4 g_orig_lvl_on_query = nullptr;
fn_il2cpp_4 g_orig_pl_on_query = nullptr;
fn_il2cpp_4 g_orig_lvl_on_page_submit = nullptr;
fn_il2cpp_4 g_orig_pl_on_page_submit = nullptr;
fn_il2cpp_4 g_orig_lvl_item_on_data = nullptr;
fn_il2cpp_4 g_orig_lvl_item_on_click = nullptr;
fn_il2cpp_ret_ptr g_orig_get_selected_server = nullptr;

// --- JNI Helpers ---
template <typename Fn>
void WithJniEnv(Fn&& fn) {
    if (!g_vm || !g_bridge_cls) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint r = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (r == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (r != JNI_OK) {
        return;
    }
    fn(env);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    if (attached) g_vm->DetachCurrentThread();
}

void CallJavaStaticStr(jmethodID mid, const char* arg) {
    if (!mid) return;
    WithJniEnv([&](JNIEnv* env) {
        jstring js = env->NewStringUTF(arg ? arg : "");
        env->CallStaticVoidMethod(g_bridge_cls, mid, js);
        env->DeleteLocalRef(js);
    });
}

void CallJavaStaticInt(jmethodID mid, int32_t arg) {
    if (!mid) return;
    WithJniEnv([&](JNIEnv* env) {
        env->CallStaticVoidMethod(g_bridge_cls, mid, static_cast<jint>(arg));
    });
}

void CallJavaStaticBool(jmethodID mid, bool arg) {
    if (!mid) return;
    WithJniEnv([&](JNIEnv* env) {
        env->CallStaticVoidMethod(g_bridge_cls, mid, static_cast<jboolean>(arg ? JNI_TRUE : JNI_FALSE));
    });
}

std::string JStringToUtf8(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* p = env->GetStringUTFChars(js, nullptr);
    std::string out = p ? p : "";
    if (p) env->ReleaseStringUTFChars(js, p);
    return out;
}

int64_t NowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// --- IL2CPP Helpers ---
void* InvokeCheckExc(void* mi, void* thiz, void** args, bool* out_had_exc) {
    if (out_had_exc) *out_had_exc = false;
    if (!mi) return nullptr;
    void* exc = nullptr;
    void* ret = g_il2cpp.runtime_invoke(mi, thiz, args, &exc);
    if (exc) {
        if (out_had_exc) *out_had_exc = true;
        LOGW("il2cpp_runtime_invoke managed exception @ %p", exc);
        return nullptr;
    }
    return ret;
}

void* Invoke(void* mi, void* thiz, void** args = nullptr) {
    return InvokeCheckExc(mi, thiz, args, nullptr);
}

std::string ReadIl2CppString(void* str_obj) {
    if (!str_obj) return {};
    auto* base = reinterpret_cast<const uint8_t*>(str_obj);
    int32_t len = 0;
    std::memcpy(&len, base + 16, sizeof(len));
    if (len <= 0 || len > 512) return {};
    const auto* u16 = reinterpret_cast<const uint16_t*>(base + 20);
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3);
    for (int32_t i = 0; i < len; ++i) {
        uint16_t ch = u16[i];
        if (ch < 0x80) {
            out.push_back(static_cast<char>(ch));
        } else if (ch < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (ch >> 6)));
            out.push_back(static_cast<char>(0x80 | (ch & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xE0 | (ch >> 12)));
            out.push_back(static_cast<char>(0x80 | ((ch >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (ch & 0x3F)));
        }
    }
    return out;
}

std::string Trim(const std::string& s) {
    size_t a = 0;
    while (a < s.size() && (s[a] == ' ' || s[a] == '\t' || s[a] == '\r' || s[a] == '\n')) ++a;
    size_t b = s.size();
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\t' || s[b - 1] == '\r' || s[b - 1] == '\n')) --b;
    return s.substr(a, b - a);
}

void UpdateSpaceBanner(void* space_screen, const char* label) {
    if (!space_screen || !g_mi_tmp_set_text || !label) return;
    void* txt_obj = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(space_screen) + g_off_space_server_name_text);
    if (!txt_obj) return;
    void* s = g_il2cpp.string_new(label);
    void* args[1] = {s};
    Invoke(g_mi_tmp_set_text, txt_obj, args);
}

void* GetOrCreateSourceConfig(int idx) {
    if (idx < 0 || idx >= static_cast<int>(kSources.size())) idx = 0;
    if (g_server_configs[idx]) return g_server_configs[idx];
    if (!g_mi_sc_create) return nullptr;

    const auto& src = kSources[idx];
    void* url_str = g_il2cpp.string_new(src.url);
    void* cargs[1] = {url_str};
    void* sc = Invoke(g_mi_sc_create, nullptr, cargs);
    if (!sc) return nullptr;

    auto* sc_bytes = reinterpret_cast<uint8_t*>(sc);
    if (std::strcmp(src.key, "official") != 0) {
        sc_bytes[g_off_sc_authenticated] = 1;
        void* hp_str = g_il2cpp.string_new(src.url);
        std::memcpy(sc_bytes + g_off_sc_homepage, &hp_str, sizeof(hp_str));
    }

    // Set ServerConfiguration.name (Reactive<string>.Set(label, true))
    if (g_il2cpp.object_get_class) {
        void* name_reactive = nullptr;
        std::memcpy(&name_reactive, sc_bytes + g_off_sc_name, sizeof(name_reactive));
        if (name_reactive) {
            void* rcls = g_il2cpp.object_get_class(name_reactive);
            void* mi_set = rcls ? g_il2cpp.class_get_method(rcls, "Set", 2) : nullptr;
            if (mi_set) {
                void* lbl = g_il2cpp.string_new(src.label);
                uint8_t notify = 1;
                void* sargs[2] = {lbl, &notify};
                Invoke(mi_set, name_reactive, sargs);
            }
        }
    }

    g_server_configs[idx] = sc;
    LOGI("Created ServerConfiguration[%d] -> %s (%s)", idx, src.label, src.url);
    if (g_mi_sc_update_server) {
        Invoke(g_mi_sc_update_server, sc, nullptr);
    }
    return sc;
}

// Populates Settings.Default.Credentials.servers & selectedServerIndex so Clang LTO-inlined
// callsites of Credentials.GetSelectedServer() also read our in-APK multi-source adapter!
void SyncManagedCredentials(int active_idx) {
    if (!g_mi_settings_get_default || !g_mi_settings_get_cred || !g_il2cpp.object_get_class) return;
    void* def_settings = Invoke(g_mi_settings_get_default, nullptr, nullptr);
    if (!def_settings) return;
    void* cred = Invoke(g_mi_settings_get_cred, def_settings, nullptr);
    if (!cred) return;

    auto* cred_bytes = reinterpret_cast<uint8_t*>(cred);
    void* servers_list = nullptr;
    std::memcpy(&servers_list, cred_bytes + g_off_cred_servers, sizeof(servers_list));
    if (servers_list && !g_cred_synced) {
        void* list_cls = g_il2cpp.object_get_class(servers_list);
        void* mi_clear = list_cls ? g_il2cpp.class_get_method(list_cls, "Clear", 0) : nullptr;
        void* mi_add = list_cls ? g_il2cpp.class_get_method(list_cls, "Add", 1) : nullptr;
        if (mi_clear && mi_add) {
            Invoke(mi_clear, servers_list, nullptr);
            for (int i = 0; i < static_cast<int>(kSources.size()); ++i) {
                if (void* sc = GetOrCreateSourceConfig(i)) {
                    void* aargs[1] = {sc};
                    Invoke(mi_add, servers_list, aargs);
                }
            }
            g_cred_synced = true;
            LOGI("Injected all %zu sources into Settings.Default.Credentials.servers!", kSources.size());
        }
    }

    void* sel_idx_reactive = nullptr;
    std::memcpy(&sel_idx_reactive, cred_bytes + g_off_cred_sel_idx, sizeof(sel_idx_reactive));
    if (sel_idx_reactive) {
        void* rcls = g_il2cpp.object_get_class(sel_idx_reactive);
        void* mi_set = rcls ? g_il2cpp.class_get_method(rcls, "Set", 2) : nullptr;
        if (mi_set) {
            int32_t idx_val = active_idx;
            uint8_t notify = 1;
            void* sargs[2] = {&idx_val, &notify};
            Invoke(mi_set, sel_idx_reactive, sargs);
        }
    }
}

void* FindActiveScreenByClass(void* klass) {
    if (!klass || !g_mi_find_objs || !g_mi_comp_get_go || !g_mi_go_active_hier) return nullptr;
    void* sys_type = g_il2cpp.type_get_object(g_il2cpp.class_get_type(klass));
    void* fargs[1] = {sys_type};
    void* arr = Invoke(g_mi_find_objs, nullptr, fargs);
    if (!arr) return nullptr;
    uint32_t len = 0;
    std::memcpy(&len, reinterpret_cast<uint8_t*>(arr) + 24, sizeof(len));
    if (len == 0) return nullptr;
    void* sp = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(arr) + 32);
    if (!sp) return nullptr;
    void* sp_go = Invoke(g_mi_comp_get_go, sp, nullptr);
    void* act_box = sp_go ? Invoke(g_mi_go_active_hier, sp_go, nullptr) : nullptr;
    uint8_t act = act_box ? *(reinterpret_cast<uint8_t*>(act_box) + 16) : 0;
    return act ? sp : nullptr;
}

void* FindActiveSpaceScreen() {
    return FindActiveScreenByClass(g_cls_space_screen);
}

void SetInputFieldText(void* input_field, const std::string& text) {
    if (!input_field || !g_mi_input_set_text) return;
    void* s = g_il2cpp.string_new(text.c_str());
    void* args[1] = {s};
    Invoke(g_mi_input_set_text, input_field, args);
}

void SetDiscoveryPage0Based(int32_t page0) {
    if (void* ld = FindActiveScreenByClass(g_cls_lvl_disc)) {
        int32_t max_p = 0;
        std::memcpy(&max_p, reinterpret_cast<uint8_t*>(ld) + g_off_lvl_disc_max_page, sizeof(max_p));
        int32_t nxt = page0;
        if (nxt < 0) nxt = 0;
        if (max_p > 0 && nxt > max_p) nxt = max_p;
        if (g_orig_lvl_on_page_submit) {
            std::string s = std::to_string(nxt);
            void* s_obj = g_il2cpp.string_new(s.c_str());
            g_orig_lvl_on_page_submit(ld, s_obj, nullptr, nullptr);
        } else if (g_mi_lvl_on_page_submit) {
            std::string s = std::to_string(nxt);
            void* s_obj = g_il2cpp.string_new(s.c_str());
            void* args[1] = {s_obj};
            Invoke(g_mi_lvl_on_page_submit, ld, args);
        }
        // Display human-friendly 1-based page number in native pageInput!
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(ld) + g_off_lvl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, std::to_string(nxt + 1));
        return;
    }
    if (void* pd = FindActiveScreenByClass(g_cls_pl_disc)) {
        int32_t max_p = 0;
        std::memcpy(&max_p, reinterpret_cast<uint8_t*>(pd) + g_off_pl_disc_max_page, sizeof(max_p));
        int32_t nxt = page0;
        if (nxt < 0) nxt = 0;
        if (max_p > 0 && nxt > max_p) nxt = max_p;
        if (g_orig_pl_on_page_submit) {
            std::string s = std::to_string(nxt);
            void* s_obj = g_il2cpp.string_new(s.c_str());
            g_orig_pl_on_page_submit(pd, s_obj, nullptr, nullptr);
        } else if (g_mi_pl_on_page_submit) {
            std::string s = std::to_string(nxt);
            void* s_obj = g_il2cpp.string_new(s.c_str());
            void* args[1] = {s_obj};
            Invoke(g_mi_pl_on_page_submit, pd, args);
        }
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(pd) + g_off_pl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, std::to_string(nxt + 1));
    }
}

void StepDiscoveryPage(int delta) {
    if (void* ld = FindActiveScreenByClass(g_cls_lvl_disc)) {
        int32_t cur = 0;
        std::memcpy(&cur, reinterpret_cast<uint8_t*>(ld) + g_off_lvl_disc_page, sizeof(cur));
        SetDiscoveryPage0Based(cur + delta);
        return;
    }
    if (void* pd = FindActiveScreenByClass(g_cls_pl_disc)) {
        int32_t cur = 0;
        std::memcpy(&cur, reinterpret_cast<uint8_t*>(pd) + g_off_pl_disc_page, sizeof(cur));
        SetDiscoveryPage0Based(cur + delta);
    }
}

void ReloadActiveDiscoveryMainThread() {
    if (void* ld = FindActiveScreenByClass(g_cls_lvl_disc)) {
        int32_t zero = 0;
        std::memcpy(reinterpret_cast<uint8_t*>(ld) + g_off_lvl_disc_page, &zero, sizeof(zero));
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(ld) + g_off_lvl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, "1");
        if (g_orig_lvl_on_page_submit) {
            void* s_obj = g_il2cpp.string_new("0");
            g_orig_lvl_on_page_submit(ld, s_obj, nullptr, nullptr);
            SetInputFieldText(inp, "1");
        } else if (g_mi_lvl_on_process_query) {
            void* s_obj = g_il2cpp.string_new("");
            void* args[1] = {s_obj};
            Invoke(g_mi_lvl_on_process_query, ld, args);
        }
    }
}

void ApplySourceIndex(int new_idx, bool show_toast) {
    int count = static_cast<int>(kSources.size());
    int idx = ((new_idx % count) + count) % count;
    g_active_idx.store(idx);
    const auto& src = kSources[idx];

    void* sc = GetOrCreateSourceConfig(idx);
    SyncManagedCredentials(idx);

    if (void* sp = FindActiveSpaceScreen()) {
        g_current_space_screen = sp;
        if (sc) {
            std::memcpy(reinterpret_cast<uint8_t*>(sp) + g_off_space_server_cfg, &sc, sizeof(sc));
        }
        UpdateSpaceBanner(sp, src.label);
    }

    if (std::strcmp(src.key, "official") != 0) {
        CallJavaStaticStr(g_mid_prewarm, src.key);
    }
    LOGI(">>> Switched Space Source -> [%d] %s (%s)", idx, src.label, src.url);
    if (show_toast) {
        std::string msg = std::string("已切换谱面源: ") + src.label;
        CallJavaStaticStr(g_mid_show_toast, msg.c_str());
    }
}

// =========================================================================
// Audio/Visual Offset Read & Write (Settings.Default.Judgement)
// =========================================================================
bool ReadReactiveFloat(void* reactive_obj, float& out_val) {
    if (!reactive_obj || !g_il2cpp.object_get_class) return false;
    void* rcls = g_il2cpp.object_get_class(reactive_obj);
    void* mi_get = rcls ? g_il2cpp.class_get_method(rcls, "get_Value", 0) : nullptr;
    if (!mi_get) return false;
    void* boxed = Invoke(mi_get, reactive_obj, nullptr);
    if (!boxed) return false;
    void* bcls = g_il2cpp.object_get_class(boxed);
    const char* bname = (bcls && g_il2cpp.class_get_name) ? g_il2cpp.class_get_name(bcls) : "";
    if (bname && std::strcmp(bname, "Double") == 0) {
        double d = 0.0;
        std::memcpy(&d, reinterpret_cast<uint8_t*>(boxed) + 16, sizeof(d));
        out_val = static_cast<float>(d);
        return true;
    }
    float f = 0.0f;
    std::memcpy(&f, reinterpret_cast<uint8_t*>(boxed) + 16, sizeof(f));
    out_val = f;
    return true;
}

bool WriteReactiveFloat(void* reactive_obj, float new_val) {
    if (!reactive_obj || !g_il2cpp.object_get_class) return false;
    void* rcls = g_il2cpp.object_get_class(reactive_obj);
    void* mi_set = rcls ? g_il2cpp.class_get_method(rcls, "Set", 2) : nullptr;
    if (!mi_set) return false;

    bool is_double = false;
    if (g_il2cpp.method_get_param && g_il2cpp.type_get_name) {
        if (void* p0 = g_il2cpp.method_get_param(mi_set, 0)) {
            char* tname = g_il2cpp.type_get_name(p0);
            if (tname) {
                if (std::strstr(tname, "Double") != nullptr) is_double = true;
            }
        }
    }
    uint8_t notify = 1;
    if (is_double) {
        double d = static_cast<double>(new_val);
        void* args[2] = {&d, &notify};
        Invoke(mi_set, reactive_obj, args);
    } else {
        float f = new_val;
        void* args[2] = {&f, &notify};
        Invoke(mi_set, reactive_obj, args);
    }
    return true;
}

void RefreshCachedOffsetsMainThread() {
    if (!g_mi_settings_get_default || !g_mi_settings_get_judgement) return;
    void* def = Invoke(g_mi_settings_get_default, nullptr, nullptr);
    if (!def) return;
    void* judge = Invoke(g_mi_settings_get_judgement, def, nullptr);
    if (!judge) return;
    if (g_mi_judge_get_music_off) {
        if (void* r = Invoke(g_mi_judge_get_music_off, judge, nullptr)) {
            float v = 0.0f;
            if (ReadReactiveFloat(r, v)) g_cached_music_offset.store(v);
        }
    }
    if (g_mi_judge_get_judge_off) {
        if (void* r = Invoke(g_mi_judge_get_judge_off, judge, nullptr)) {
            float v = 0.0f;
            if (ReadReactiveFloat(r, v)) g_cached_judge_offset.store(v);
        }
    }
}

void ApplyOffsetsMainThread(float music_sec, float judge_sec) {
    if (!g_mi_settings_get_default || !g_mi_settings_get_judgement) return;
    void* def = Invoke(g_mi_settings_get_default, nullptr, nullptr);
    if (!def) return;
    void* judge = Invoke(g_mi_settings_get_judgement, def, nullptr);
    if (!judge) return;

    bool ok1 = false, ok2 = false;
    if (g_mi_judge_get_music_off) {
        if (void* r = Invoke(g_mi_judge_get_music_off, judge, nullptr)) {
            ok1 = WriteReactiveFloat(r, music_sec);
        }
    }
    if (g_mi_judge_get_judge_off) {
        if (void* r = Invoke(g_mi_judge_get_judge_off, judge, nullptr)) {
            ok2 = WriteReactiveFloat(r, judge_sec);
        }
    }
    if (g_mi_settings_save) {
        Invoke(g_mi_settings_save, def, nullptr);
    }
    g_cached_music_offset.store(music_sec);
    g_cached_judge_offset.store(judge_sec);
    // Immediately reload SettingsScreen.listing (SettingsList.Reload()) so DecimalSetting rows redraw live!
    if (void* ss = FindActiveScreenByClass(g_cls_settings_screen)) {
        bool reloaded = false;
        if (g_off_settings_screen_listing != 0 && g_mi_settings_list_reload) {
            void* listing = nullptr;
            std::memcpy(&listing, reinterpret_cast<uint8_t*>(ss) + g_off_settings_screen_listing, sizeof(listing));
            if (listing) {
                Invoke(g_mi_settings_list_reload, listing, nullptr);
                reloaded = true;
                LOGI("Called SettingsScreen.listing.Reload() to refresh Settings UI live!");
            }
        }
        if (!reloaded && g_mi_settings_screen_get_tab_idx && g_mi_settings_screen_on_tab_chg) {
            void* ibox = Invoke(g_mi_settings_screen_get_tab_idx, ss, nullptr);
            if (ibox) {
                int32_t tab_idx = 0;
                std::memcpy(&tab_idx, reinterpret_cast<uint8_t*>(ibox) + 16, sizeof(tab_idx));
                int32_t temp_idx = (tab_idx == 0) ? 1 : 0;
                void* args_tmp[1] = {&temp_idx};
                void* args_cur[1] = {&tab_idx};
                Invoke(g_mi_settings_screen_on_tab_chg, ss, args_tmp);
                Invoke(g_mi_settings_screen_on_tab_chg, ss, args_cur);
            }
        }
    }
    LOGI("Applied calibrated offsets: music=%.4fs (ok=%d) judge=%.4fs (ok=%d) & saved settings.json",
         music_sec, ok1 ? 1 : 0, judge_sec, ok2 ? 1 : 0);
}

// =========================================================================
// Clean Folder Install + Overwrite + Per-Source Collection (Playlist)
// =========================================================================
void RefreshSongSelectGroupings() {
    if (!g_mi_settings_get_default || !g_mi_settings_get_songselect || !g_mi_songselect_update_groupings) return;
    void* def = Invoke(g_mi_settings_get_default, nullptr, nullptr);
    void* ss = def ? Invoke(g_mi_settings_get_songselect, def, nullptr) : nullptr;
    if (ss) {
        Invoke(g_mi_songselect_update_groupings, ss, nullptr);
    }
}

void* FindPlaylistByName(void* lib, const std::string& target_name) {
    if (!lib || !g_mi_dl_get_playlists || !g_mi_pl_get_name || !g_il2cpp.object_get_class) return nullptr;
    void* pls = Invoke(g_mi_dl_get_playlists, lib, nullptr);
    if (!pls) return nullptr;
    void* pcls = g_il2cpp.object_get_class(pls);
    void* mi_count = pcls ? g_il2cpp.class_get_method(pcls, "get_Count", 0) : nullptr;
    void* mi_get_item = pcls ? g_il2cpp.class_get_method(pcls, "get_Item", 1) : nullptr;
    if (mi_count && mi_get_item) {
        void* cbox = Invoke(mi_count, pls, nullptr);
        int32_t cnt = 0;
        if (cbox) std::memcpy(&cnt, reinterpret_cast<uint8_t*>(cbox) + 16, sizeof(cnt));
        for (int32_t i = 0; i < cnt; ++i) {
            int32_t idx = i;
            void* args[1] = {&idx};
            void* pl = Invoke(mi_get_item, pls, args);
            if (!pl) continue;
            std::string nm = ReadIl2CppString(Invoke(g_mi_pl_get_name, pl, nullptr));
            if (nm == target_name) return pl;
        }
    }
    return nullptr;
}

void DeleteLevelFromLibraryMainThread(const std::string& folder_name) {
    if (!g_mi_dl_get_instance || folder_name.empty()) return;
    void* lib = Invoke(g_mi_dl_get_instance, nullptr, nullptr);
    if (!lib) return;

    // 1. Delete via DataLibrary.DeleteLevelWithFiles(...) matching parameter 0 type dynamically
    if (g_mi_dl_delete_level) {
        bool takes_string = false;
        if (g_il2cpp.method_get_param && g_il2cpp.type_get_name) {
            if (void* p0 = g_il2cpp.method_get_param(g_mi_dl_delete_level, 0)) {
                char* tn = g_il2cpp.type_get_name(p0);
                if (tn && std::strstr(tn, "String") != nullptr) takes_string = true;
            }
        }
        if (takes_string) {
            void* s = g_il2cpp.string_new(folder_name.c_str());
            void* args[1] = {s};
            Invoke(g_mi_dl_delete_level, lib, args);
        } else if (g_mi_dl_get_level_metadata) {
            void* meta = Invoke(g_mi_dl_get_level_metadata, lib, nullptr);
            if (meta && g_il2cpp.object_get_class) {
                void* mcls = g_il2cpp.object_get_class(meta);
                void* mi_contains = mcls ? g_il2cpp.class_get_method(mcls, "ContainsKey", 1) : nullptr;
                void* mi_get = mcls ? g_il2cpp.class_get_method(mcls, "get_Item", 1) : nullptr;
                if (mi_contains && mi_get) {
                    void* key = g_il2cpp.string_new(folder_name.c_str());
                    void* cargs[1] = {key};
                    void* has_box = Invoke(mi_contains, meta, cargs);
                    uint8_t has = has_box ? *(reinterpret_cast<uint8_t*>(has_box) + 16) : 0;
                    if (has) {
                        void* lvl = Invoke(mi_get, meta, cargs);
                        if (lvl) {
                            void* dargs[1] = {lvl};
                            Invoke(g_mi_dl_delete_level, lib, dargs);
                        }
                    }
                }
            }
        }
    }

    // 2. Remove folder_name from any Playlist.levelIds
    if (g_mi_dl_get_playlists && g_off_pl_level_ids != 0 && g_il2cpp.object_get_class) {
        void* pls = Invoke(g_mi_dl_get_playlists, lib, nullptr);
        if (pls) {
            void* pcls = g_il2cpp.object_get_class(pls);
            void* mi_count = pcls ? g_il2cpp.class_get_method(pcls, "get_Count", 0) : nullptr;
            void* mi_get_item = pcls ? g_il2cpp.class_get_method(pcls, "get_Item", 1) : nullptr;
            if (mi_count && mi_get_item) {
                void* cbox = Invoke(mi_count, pls, nullptr);
                int32_t cnt = 0;
                if (cbox) std::memcpy(&cnt, reinterpret_cast<uint8_t*>(cbox) + 16, sizeof(cnt));
                for (int32_t i = 0; i < cnt; ++i) {
                    int32_t idx = i;
                    void* iargs[1] = {&idx};
                    void* pl = Invoke(mi_get_item, pls, iargs);
                    if (!pl) continue;
                    void* lids = nullptr;
                    std::memcpy(&lids, reinterpret_cast<uint8_t*>(pl) + g_off_pl_level_ids, sizeof(lids));
                    if (!lids) continue;
                    void* lcls = g_il2cpp.object_get_class(lids);
                    void* mi_rem = lcls ? g_il2cpp.class_get_method(lcls, "Remove", 1) : nullptr;
                    if (mi_rem) {
                        void* s = g_il2cpp.string_new(folder_name.c_str());
                        void* rargs[1] = {s};
                        void* rbox = Invoke(mi_rem, lids, rargs);
                        uint8_t removed = rbox ? *(reinterpret_cast<uint8_t*>(rbox) + 16) : 0;
                        if (removed && g_mi_pl_save) Invoke(g_mi_pl_save, pl, nullptr);
                    }
                }
            }
        }
    }

    if (g_mi_dl_save) Invoke(g_mi_dl_save, lib, nullptr);
    g_need_refresh_groupings.store(true);
    LOGI("Deleted level '%s' from DataLibrary & playlists.", folder_name.c_str());
}

std::string GetDataLibraryLevelsDir() {
    if (!g_fld_dl_levels_dir || !g_il2cpp.field_static_get_value) return {};
    void* str_obj = nullptr;
    g_il2cpp.field_static_get_value(g_fld_dl_levels_dir, &str_obj);
    return ReadIl2CppString(str_obj);
}

void* FindLevelInMetadata(void* lib, const std::string& folder_name) {
    if (!lib || folder_name.empty() || !g_mi_dl_get_level_metadata || !g_il2cpp.object_get_class) return nullptr;
    void* meta = Invoke(g_mi_dl_get_level_metadata, lib, nullptr);
    if (!meta) return nullptr;
    void* mcls = g_il2cpp.object_get_class(meta);
    void* mi_contains = mcls ? g_il2cpp.class_get_method(mcls, "ContainsKey", 1) : nullptr;
    void* mi_get_item = mcls ? g_il2cpp.class_get_method(mcls, "get_Item", 1) : nullptr;
    if (!mi_contains || !mi_get_item) return nullptr;
    void* k = g_il2cpp.string_new(folder_name.c_str());
    void* args[1] = {k};
    void* cbox = Invoke(mi_contains, meta, args);
    if (!cbox || *(reinterpret_cast<uint8_t*>(cbox) + 16) == 0) return nullptr;
    return Invoke(mi_get_item, meta, args);
}

// Inspects Level.Difficulties (List<Difficulty> or Difficulty[]) -> returns count & highest non-null Difficulty*
int32_t InspectLevelDifficulties(void* lvl, void** out_best_diff) {
    if (out_best_diff) *out_best_diff = nullptr;
    if (!lvl || !g_mi_level_get_diffs || !g_il2cpp.object_get_class) return 0;
    void* diffs = Invoke(g_mi_level_get_diffs, lvl, nullptr);
    if (!diffs) return 0;
    void* dcls = g_il2cpp.object_get_class(diffs);
    void* mi_count = dcls ? g_il2cpp.class_get_method(dcls, "get_Count", 0) : nullptr;
    void* mi_get_item = dcls ? g_il2cpp.class_get_method(dcls, "get_Item", 1) : nullptr;
    int32_t valid_cnt = 0;
    void* best = nullptr;
    if (mi_count && mi_get_item) {
        void* cbox = Invoke(mi_count, diffs, nullptr);
        int32_t cnt = 0;
        if (cbox) std::memcpy(&cnt, reinterpret_cast<uint8_t*>(cbox) + 16, sizeof(cnt));
        for (int32_t i = 0; i < cnt; ++i) {
            int32_t idx = i;
            void* args[1] = {&idx};
            void* d = Invoke(mi_get_item, diffs, args);
            if (d) {
                ++valid_cnt;
                best = d;
            }
        }
    } else {
        // Fallback: IL2CPP managed array (length @ +24, elements @ +32)
        uint32_t len = 0;
        std::memcpy(&len, reinterpret_cast<uint8_t*>(diffs) + 24, sizeof(len));
        if (len > 0 && len <= 16) {
            auto** items = reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(diffs) + 32);
            for (uint32_t i = 0; i < len; ++i) {
                if (items[i]) {
                    ++valid_cnt;
                    best = items[i];
                }
            }
        }
    }
    if (out_best_diff) *out_best_diff = best;
    return valid_cnt;
}

bool IsLevelIndexedWithDifficulties(const std::string& folder_name) {
    if (!g_mi_dl_get_instance || folder_name.empty()) return false;
    void* lib = Invoke(g_mi_dl_get_instance, nullptr, nullptr);
    if (!lib) return false;
    void* lvl = FindLevelInMetadata(lib, folder_name);
    if (!lvl) return false;
    return InspectLevelDifficulties(lvl, nullptr) > 0;
}

std::string InstallChartToCollectionSync(
        const std::string& level_dir_path,
        const std::string& folder_name,
        const std::string& collection_name,
        bool force_overwrite) {
    if (!g_mi_dl_get_instance || !g_mi_dl_install_level) {
        LOGE("InstallChartToCollectionSync: DataLibrary methods unresolved!");
        return "DataLibrary API 未就绪";
    }
    void* lib = Invoke(g_mi_dl_get_instance, nullptr, nullptr);
    if (!lib) {
        LOGE("DataLibrary.Instance is null!");
        return "DataLibrary.Instance 为空";
    }

    // Remove old metadata entry on overwrite WITHOUT deleting the newly written final folder!
    if (force_overwrite && g_mi_dl_get_level_metadata && g_il2cpp.object_get_class) {
        void* meta = Invoke(g_mi_dl_get_level_metadata, lib, nullptr);
        if (meta) {
            void* mcls = g_il2cpp.object_get_class(meta);
            void* mi_rem = mcls ? g_il2cpp.class_get_method(mcls, "Remove", 1) : nullptr;
            if (mi_rem) {
                void* k = g_il2cpp.string_new(folder_name.c_str());
                void* rargs[1] = {k};
                Invoke(mi_rem, meta, rargs);
            }
        }
    }

    // 1. Call DataLibrary.InstallLevel(finalLevelDirPath, true).
    // Because level_dir_path ALREADY equals Path.Combine(LevelsDirectory, folder_name),
    // InstallLevel skips Directory.Move completely (zero FUSE/EBUSY/EXDEV failure on Xiaomi HyperOS / Android 14+!).
    void* path_str = g_il2cpp.string_new(level_dir_path.c_str());
    uint8_t use_folder_name = 1;
    void* iargs[2] = {path_str, &use_folder_name};
    Invoke(g_mi_dl_install_level, lib, iargs);

    // 2. Verify LevelMetadata actually indexed folder_name WITH >=1 valid Difficulty!
    // Never silently insert a broken 0-difficulty level if SimaiSharp threw UndefinedNotationException!
    bool indexed = false;
    int32_t diff_cnt = 0;
    bool parse_exc = false;
    if (void* existing = FindLevelInMetadata(lib, folder_name)) {
        diff_cnt = InspectLevelDifficulties(existing, nullptr);
        indexed = (diff_cnt > 0);
    }

    if (!indexed && g_mi_dl_get_level_metadata && g_mi_level_from_rel && g_mi_level_update && g_il2cpp.object_get_class) {
        void* meta = Invoke(g_mi_dl_get_level_metadata, lib, nullptr);
        void* mcls = meta ? g_il2cpp.object_get_class(meta) : nullptr;
        void* mi_set_item = mcls ? g_il2cpp.class_get_method(mcls, "set_Item", 2) : nullptr;
        void* mi_rem = mcls ? g_il2cpp.class_get_method(mcls, "Remove", 1) : nullptr;
        if (meta && mi_set_item) {
            LOGW("InstallLevel did not produce valid indexed level for '%s' (diffs=%d); retrying Level::FromRelativePath + Update...",
                 folder_name.c_str(), diff_cnt);
            void* k = g_il2cpp.string_new(folder_name.c_str());
            void* fargs[1] = {k};
            void* lvl = Invoke(g_mi_level_from_rel, nullptr, fargs);
            if (lvl) {
                InvokeCheckExc(g_mi_level_update, lvl, nullptr, &parse_exc);
                diff_cnt = InspectLevelDifficulties(lvl, nullptr);
                if (!parse_exc && diff_cnt > 0) {
                    void* sargs[2] = {k, lvl};
                    Invoke(mi_set_item, meta, sargs);
                    indexed = true;
                } else if (mi_rem) {
                    // Clean up broken 0-diff entry so collections never point to an invisible ghost chart
                    void* rargs[1] = {k};
                    Invoke(mi_rem, meta, rargs);
                }
            }
        }
    }
    LOGI("InstallChartToCollectionSync('%s') -> folder='%s' indexed=%d diffs=%d exc=%d",
         level_dir_path.c_str(), folder_name.c_str(), indexed ? 1 : 0, diff_cnt, parse_exc ? 1 : 0);

    // 3. Attach to per-source Collection safely on Unity Main Thread (only when valid & indexed!)
    if (indexed && !collection_name.empty()) {
        std::lock_guard<std::mutex> lk(g_job_mu);
        g_playlist_jobs.push_back(PlaylistAttachJob{folder_name, collection_name});
    }

    // 4. Persist DataLibrary cache & flag Unity main thread to refresh SongSelect groupings!
    if (g_mi_dl_save) Invoke(g_mi_dl_save, lib, nullptr);
    g_need_refresh_groupings.store(true);
    if (indexed) return {};
    if (parse_exc) return "谱面语法解析失败（包含 AstroDX 暂不支持的 Majdata 扩展记号）";
    return "谱面已下载但未解析出有效难度，请检查谱面内容或点击刷新重试";
}

void AttachToPlaylistMainThread(const PlaylistAttachJob& job) {
    if (!g_mi_dl_get_instance || job.collection_name.empty() || g_off_pl_level_ids == 0) return;
    void* lib = Invoke(g_mi_dl_get_instance, nullptr, nullptr);
    if (!lib) return;

    void* pl = FindPlaylistByName(lib, job.collection_name);
    if (!pl && g_mi_pl_create_by_name) {
        void* cname = g_il2cpp.string_new(job.collection_name.c_str());
        void* cargs[1] = {cname};
        pl = Invoke(g_mi_pl_create_by_name, nullptr, cargs);
        if (pl && g_mi_dl_add_playlist) {
            void* aargs[1] = {pl};
            Invoke(g_mi_dl_add_playlist, lib, aargs);
            LOGI("Created new AstroDX Collection '%s'!", job.collection_name.c_str());
        }
    }
    if (pl) {
        void* lids = nullptr;
        std::memcpy(&lids, reinterpret_cast<uint8_t*>(pl) + g_off_pl_level_ids, sizeof(lids));
        if (lids && g_il2cpp.object_get_class) {
            void* lcls = g_il2cpp.object_get_class(lids);
            void* mi_contains = lcls ? g_il2cpp.class_get_method(lcls, "Contains", 1) : nullptr;
            void* mi_add = lcls ? g_il2cpp.class_get_method(lcls, "Add", 1) : nullptr;
            void* fstr = g_il2cpp.string_new(job.folder_name.c_str());
            void* fargs[1] = {fstr};
            bool already = false;
            if (mi_contains) {
                void* cbox = Invoke(mi_contains, lids, fargs);
                if (cbox) already = (*(reinterpret_cast<uint8_t*>(cbox) + 16) != 0);
            }
            if (!already && mi_add) {
                Invoke(mi_add, lids, fargs);
            }
        }
        if (g_mi_pl_save) Invoke(g_mi_pl_save, pl, nullptr);
        if (g_mi_dl_save) Invoke(g_mi_dl_save, lib, nullptr);
        LOGI("Saved level '%s' into Collection '%s'!", job.folder_name.c_str(), job.collection_name.c_str());
    }
    RefreshSongSelectGroupings();
}

void* FindAnyObjectByClass(void* klass) {
    if (!klass || !g_mi_find_objs || !g_il2cpp.class_get_type || !g_il2cpp.type_get_object) return nullptr;
    void* sys_type = g_il2cpp.type_get_object(g_il2cpp.class_get_type(klass));
    void* fargs[1] = {sys_type};
    void* arr = Invoke(g_mi_find_objs, nullptr, fargs);
    if (!arr) return nullptr;
    uint32_t len = 0;
    std::memcpy(&len, reinterpret_cast<uint8_t*>(arr) + 24, sizeof(len));
    if (len == 0) return nullptr;
    return *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(arr) + 32);
}

void StepJumpJobMainThread() {
    if (!g_has_active_jump) return;
    if (!g_mi_dl_get_instance) {
        g_has_active_jump = false;
        return;
    }
    void* lib = Invoke(g_mi_dl_get_instance, nullptr, nullptr);
    void* lvl = lib ? FindLevelInMetadata(lib, g_active_jump.folder_name) : nullptr;
    void* best_diff = nullptr;
    int32_t dcnt = lvl ? InspectLevelDifficulties(lvl, &best_diff) : 0;
    if (!best_diff || dcnt == 0) {
        LOGW("JumpToLevel: level '%s' not indexed with valid difficulties!", g_active_jump.folder_name.c_str());
        CallJavaStaticStr(g_mid_show_toast, "未能跳转到曲目：该谱面尚未入库");
        g_has_active_jump = false;
        return;
    }

    // Stage 0: Pop LevelDiscovery / PlaylistDiscovery ONCE (never pop in a tight loop while tween is active!)
    if (g_active_jump.stage == 0) {
        RefreshSongSelectGroupings();
        void* nav = FindAnyObjectByClass(g_cls_navigation);
        bool in_sub = (FindActiveScreenByClass(g_cls_lvl_disc) != nullptr)
                || (FindActiveScreenByClass(g_cls_pl_disc) != nullptr);
        if (in_sub && nav && g_mi_nav_pop) {
            Invoke(g_mi_nav_pop, nav, nullptr);
            LOGI("JumpToLevel('%s'): popped Space discovery screen...", g_active_jump.folder_name.c_str());
        }
        g_active_jump.stage = 1;
        g_active_jump.wait_frames = 0;
        return;
    }

    // Stage 1: Wait for discovery pop tween, then pop SpaceScreen ONCE (never pop HomeScreen!)
    if (g_active_jump.stage == 1) {
        if (++g_active_jump.wait_frames < 18) return;
        void* nav = FindAnyObjectByClass(g_cls_navigation);
        if (FindActiveScreenByClass(g_cls_space_screen) != nullptr && nav && g_mi_nav_pop) {
            Invoke(g_mi_nav_pop, nav, nullptr);
            LOGI("JumpToLevel('%s'): popped SpaceScreen...", g_active_jump.folder_name.c_str());
        }
        g_active_jump.stage = 2;
        g_active_jump.wait_frames = 0;
        return;
    }

    // Stage 2: Wait for HomeScreen to become active, then push LevelSelectionScreen!
    if (g_active_jump.stage == 2) {
        ++g_active_jump.wait_frames;
        if (g_active_jump.wait_frames < 18) return;
        if (FindActiveScreenByClass(g_cls_lvl_select_screen) != nullptr) {
            g_active_jump.stage = 3;
            g_active_jump.wait_frames = 0;
            return;
        }
        if (void* hs = FindActiveScreenByClass(g_cls_home_screen)) {
            if (g_mi_home_on_song_select) {
                Invoke(g_mi_home_on_song_select, hs, nullptr);
                LOGI("JumpToLevel('%s'): opened SongSelect via HomeScreen!", g_active_jump.folder_name.c_str());
                g_active_jump.stage = 3;
                g_active_jump.wait_frames = 0;
                return;
            }
        }
        if (g_active_jump.wait_frames > 120) {
            g_has_active_jump = false;
        }
        return;
    }

    // Stage 3: Wait until LevelSelectionScreen is active & initialized, then select the target Difficulty!
    if (g_active_jump.stage == 3) {
        ++g_active_jump.wait_frames;
        void* lss = FindActiveScreenByClass(g_cls_lvl_select_screen);
        if (lss && g_active_jump.wait_frames >= 22) {
            RefreshSongSelectGroupings();
            if (g_mi_lvl_select_select) {
                void* sargs[1] = {best_diff};
                Invoke(g_mi_lvl_select_select, nullptr, sargs);
            }
            LOGI("JumpToLevel('%s'): selected target Difficulty inside active LevelSelectionScreen!",
                 g_active_jump.folder_name.c_str());
            g_has_active_jump = false;
        } else if (g_active_jump.wait_frames > 150) {
            g_has_active_jump = false;
        }
    }
}

void ProcessMainThreadJobs() {
    std::vector<PlaylistAttachJob> pl_jobs;
    std::vector<OffsetJob> offsets;
    std::vector<JumpJob> jumps;
    {
        std::lock_guard<std::mutex> lk(g_job_mu);
        pl_jobs.swap(g_playlist_jobs);
        offsets.swap(g_offset_jobs);
        jumps.swap(g_jump_jobs);
    }
    for (const auto& pj : pl_jobs) {
        AttachToPlaylistMainThread(pj);
    }
    for (const auto& off : offsets) {
        ApplyOffsetsMainThread(off.music_offset_sec, off.judge_offset_sec);
    }
    if (g_need_refresh_groupings.exchange(false)) {
        RefreshSongSelectGroupings();
    }
    if (!jumps.empty()) {
        g_active_jump = jumps.back();
        g_has_active_jump = true;
    }
    StepJumpJobMainThread();

    int32_t sw_src = g_pending_switch_source.exchange(-1);
    if (sw_src >= 0) {
        ApplySourceIndex(sw_src, true);
        ReloadActiveDiscoveryMainThread();
    }
    if (g_pending_reload_discovery.exchange(false)) {
        ReloadActiveDiscoveryMainThread();
    }
    int32_t tgt_page = g_pending_set_page.exchange(-1);
    if (tgt_page >= 0) {
        SetDiscoveryPage0Based(tgt_page);
    }
}

void PeriodicUiSync() {
    if (!g_mi_find_objs || !g_il2cpp.class_get_type || !g_il2cpp.type_get_object) return;

    // 1. Keep HomeScreen's Selection/Space ('空间') button permanently visible on zh-CN
    if (g_cls_action_button && g_mi_comp_get_go && g_mi_obj_get_name &&
        g_mi_comp_get_tr && g_mi_tr_get_parent && g_mi_tr_child_count &&
        g_mi_tr_get_child && g_mi_go_active_hier && g_mi_go_set_active) {
        void* ab_sys_type = g_il2cpp.type_get_object(g_il2cpp.class_get_type(g_cls_action_button));
        void* fargs[1] = {ab_sys_type};
        void* arr = Invoke(g_mi_find_objs, nullptr, fargs);
        if (arr) {
            uint32_t len = 0;
            std::memcpy(&len, reinterpret_cast<uint8_t*>(arr) + 24, sizeof(len));
            auto** items = reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(arr) + 32);
            for (uint32_t i = 0; i < len; ++i) {
                void* comp = items[i];
                if (!comp) continue;
                void* go = Invoke(g_mi_comp_get_go, comp, nullptr);
                if (!go) continue;
                std::string nm = ReadIl2CppString(Invoke(g_mi_obj_get_name, go, nullptr));
                if (nm == "Wiki") {
                    void* tr = Invoke(g_mi_comp_get_tr, comp, nullptr);
                    void* sel_tr = tr ? Invoke(g_mi_tr_get_parent, tr, nullptr) : nullptr;
                    if (sel_tr) {
                        void* cnt_box = Invoke(g_mi_tr_child_count, sel_tr, nullptr);
                        int32_t kcnt = 0;
                        if (cnt_box) std::memcpy(&kcnt, reinterpret_cast<uint8_t*>(cnt_box) + 16, sizeof(kcnt));
                        for (int32_t k = 0; k < kcnt; ++k) {
                            int32_t ci = k;
                            void* cargs[1] = {&ci};
                            void* ch = Invoke(g_mi_tr_get_child, sel_tr, cargs);
                            void* ch_go = ch ? Invoke(g_mi_comp_get_go, ch, nullptr) : nullptr;
                            if (!ch_go) continue;
                            if (ReadIl2CppString(Invoke(g_mi_obj_get_name, ch_go, nullptr)) == "Space") {
                                void* act_box = Invoke(g_mi_go_active_hier, ch_go, nullptr);
                                uint8_t act = act_box ? *(reinterpret_cast<uint8_t*>(act_box) + 16) : 1;
                                if (!act) {
                                    uint8_t t = 1;
                                    void* sargs[1] = {&t};
                                    Invoke(g_mi_go_set_active, ch_go, sargs);
                                    LOGI("Unlocked Space ('空间') button on HomeScreen!");
                                }
                            }
                        }
                    }
                    break;
                }
            }
        }
    }

    // 2. Keep active SpaceScreen synced with selected source label & config
    if (void* sp = FindActiveSpaceScreen()) {
        g_current_space_screen = sp;
        int idx = g_active_idx.load();
        if (void* target_sc = GetOrCreateSourceConfig(idx)) {
            void* cur_cfg = nullptr;
            std::memcpy(&cur_cfg, reinterpret_cast<uint8_t*>(sp) + g_off_space_server_cfg, sizeof(cur_cfg));
            if (cur_cfg != target_sc) {
                std::memcpy(reinterpret_cast<uint8_t*>(sp) + g_off_space_server_cfg, &target_sc, sizeof(target_sc));
            }
            UpdateSpaceBanner(sp, kSources[idx].label);
        }
    }

    // 3. Show "⏱ 延迟校准向导" pill ONLY while SettingsScreen is open + keep offset cache fresh
    bool in_settings = (FindActiveScreenByClass(g_cls_settings_screen) != nullptr);
    if (in_settings) {
        RefreshCachedOffsetsMainThread();
    }
    if (in_settings != g_last_settings_visible) {
        g_last_settings_visible = in_settings;
        CallJavaStaticBool(g_mid_set_settings_overlay, in_settings);
    }

    // 4. Show compact SpaceFilterBar ONLY while SpaceLevelDiscoveryScreen is active,
    //    sync 1-based page display, and flip AstroDX's buggy left-pointing "Next Page" arrow right!
    void* active_ld = FindActiveScreenByClass(g_cls_lvl_disc);
    bool in_lvl_disc = (active_ld != nullptr);
    if (in_lvl_disc != g_last_space_disc_visible) {
        g_last_space_disc_visible = in_lvl_disc;
        CallJavaStaticBool(g_mid_set_space_disc_overlay, in_lvl_disc);
        if (in_lvl_disc) {
            int32_t cur = 0;
            std::memcpy(&cur, reinterpret_cast<uint8_t*>(active_ld) + g_off_lvl_disc_page, sizeof(cur));
            void* inp = nullptr;
            std::memcpy(&inp, reinterpret_cast<uint8_t*>(active_ld) + g_off_lvl_disc_page_input, sizeof(inp));
            SetInputFieldText(inp, std::to_string(cur + 1));
        }
    }
    if (in_lvl_disc && !g_next_arrow_flipped && g_cls_action_button && g_mi_tr_get_local_scale && g_mi_tr_set_local_scale) {
        void* ab_sys_type = g_il2cpp.type_get_object(g_il2cpp.class_get_type(g_cls_action_button));
        void* fargs[1] = {ab_sys_type};
        void* arr = Invoke(g_mi_find_objs, nullptr, fargs);
        if (arr) {
            uint32_t len = 0;
            std::memcpy(&len, reinterpret_cast<uint8_t*>(arr) + 24, sizeof(len));
            auto** items = reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(arr) + 32);
            for (uint32_t i = 0; i < len; ++i) {
                void* comp = items[i];
                if (!comp) continue;
                void* go = Invoke(g_mi_comp_get_go, comp, nullptr);
                if (!go) continue;
                if (Trim(ReadIl2CppString(Invoke(g_mi_obj_get_name, go, nullptr))) == "Next Page") {
                    void* tr = Invoke(g_mi_comp_get_tr, comp, nullptr);
                    // Flip ONLY the centered child icon Transform (never the parent button whose pivot shifts it!)
                    if (tr && g_mi_tr_child_count && g_mi_tr_get_child) {
                        void* cbox = Invoke(g_mi_tr_child_count, tr, nullptr);
                        int32_t kcnt = 0;
                        if (cbox) std::memcpy(&kcnt, reinterpret_cast<uint8_t*>(cbox) + 16, sizeof(kcnt));
                        for (int32_t k = 0; k < kcnt; ++k) {
                            int32_t ci = k;
                            void* cargs[1] = {&ci};
                            void* ch = Invoke(g_mi_tr_get_child, tr, cargs);
                            if (!ch) continue;
                            void* sbox = Invoke(g_mi_tr_get_local_scale, ch, nullptr);
                            if (sbox) {
                                float vec[3] = {1.f, 1.f, 1.f};
                                std::memcpy(vec, reinterpret_cast<uint8_t*>(sbox) + 16, sizeof(vec));
                                if (vec[0] > 0.f) {
                                    vec[0] = -vec[0];
                                    void* sargs[1] = {vec};
                                    Invoke(g_mi_tr_set_local_scale, ch, sargs);
                                }
                            }
                        }
                        g_next_arrow_flipped = true;
                        LOGI("Flipped Next Page child icon horizontally to point right!");
                    }
                    break;
                }
            }
        }
    }
}

// --- Hook Detours (NOTE: Never hook SpaceScreen.OnPush as void because it returns PrimeTween.Sequence!) ---
void Hook_EventSystem_Update(void* a0, void* a1, void* a2, void* a3) {
    if (g_orig_es_update) {
        g_orig_es_update(a0, a1, a2, a3);
    }
    static bool synced_once = false;
    if (!synced_once) {
        synced_once = true;
        ApplySourceIndex(0, false);
        RefreshCachedOffsetsMainThread();
    }
    ProcessMainThreadJobs();
    static uint32_t tick = 0;
    if ((++tick % 30u) == 1u) {
        PeriodicUiSync();
    }
}

void Hook_LevelGridItem_OnClick(void* a0, void* a1, void* a2, void* a3) {
    int32_t lid = 0;
    if (a0 && g_off_grid_item_snapshot != 0 && g_il2cpp.object_get_class) {
        void* snap = nullptr;
        std::memcpy(&snap, reinterpret_cast<uint8_t*>(a0) + g_off_grid_item_snapshot, sizeof(snap));
        if (snap && reinterpret_cast<uintptr_t>(snap) > 0x100000ULL) {
            void* scls = g_il2cpp.object_get_class(snap);
            void* mi_get_id = scls ? g_il2cpp.class_get_method(scls, "get_Id", 0) : nullptr;
            if (mi_get_id) {
                void* id_box = Invoke(mi_get_id, snap, nullptr);
                if (id_box) {
                    std::memcpy(&lid, reinterpret_cast<uint8_t*>(id_box) + 16, sizeof(lid));
                }
            }
        }
    }
    // Intercept adapter charts (Majdata 200k+, SAOP 600k+, ADXC 900k+) to open Chart Detail Dialog!
    if (lid >= 200000 && g_mid_open_chart_detail) {
        int64_t now = NowMs();
        if (now - g_last_action_ms.load() >= 250) {
            g_last_action_ms.store(now);
            LOGI("Opening ChartDetailDialog for levelId=%d", lid);
            CallJavaStaticInt(g_mid_open_chart_detail, lid);
        }
        return;
    }
    LOGI("LevelGridItem_OnClick passthrough (lid=%d, off=0x%x)", lid, g_off_grid_item_snapshot);
    if (g_orig_lvl_item_on_click) {
        g_orig_lvl_item_on_click(a0, a1, a2, a3);
    }
}

void* Hook_Credentials_GetSelectedServer(void* thiz, void* method) {
    int idx = g_active_idx.load();
    if (void* sc = GetOrCreateSourceConfig(idx)) {
        return sc;
    }
    return g_orig_get_selected_server ? g_orig_get_selected_server(thiz, method) : nullptr;
}

void Hook_SpaceScreen_OnOpenHomepage(void* thiz, void* /*method*/) {
    g_current_space_screen = thiz;
    int64_t now = NowMs();
    if (now - g_last_action_ms.load() < 300) return;
    g_last_action_ms.store(now);

    int idx = g_active_idx.load();
    const char* key = kSources[idx].key;
    LOGI("Opening verification WebView for active source: %s", key);
    CallJavaStaticStr(g_mid_open_verify, key);
}

void Hook_LevelDiscovery_OnPageInputSubmitted(void* a0, void* a1, void* a2, void* a3) {
    // Convert human 1-based page input ("1" -> 0, "2" -> 1) before invoking original 0-based handler!
    int32_t p0 = 0;
    std::string raw = Trim(ReadIl2CppString(a1));
    try {
        int32_t p1 = std::stoi(raw);
        p0 = (p1 > 0) ? (p1 - 1) : 0;
    } catch (...) {
        p0 = 0;
    }
    if (a0) {
        int32_t max_p = 0;
        std::memcpy(&max_p, reinterpret_cast<uint8_t*>(a0) + g_off_lvl_disc_max_page, sizeof(max_p));
        if (max_p > 0 && p0 > max_p) p0 = max_p;
    }
    void* zero_based_str = g_il2cpp.string_new(std::to_string(p0).c_str());
    if (g_orig_lvl_on_page_submit) {
        g_orig_lvl_on_page_submit(a0, zero_based_str, a2, a3);
    }
    if (a0) {
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(a0) + g_off_lvl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, std::to_string(p0 + 1));
    }
}

void Hook_PlaylistDiscovery_OnPageInputSubmitted(void* a0, void* a1, void* a2, void* a3) {
    int32_t p0 = 0;
    std::string raw = Trim(ReadIl2CppString(a1));
    try {
        int32_t p1 = std::stoi(raw);
        p0 = (p1 > 0) ? (p1 - 1) : 0;
    } catch (...) {
        p0 = 0;
    }
    void* zero_based_str = g_il2cpp.string_new(std::to_string(p0).c_str());
    if (g_orig_pl_on_page_submit) {
        g_orig_pl_on_page_submit(a0, zero_based_str, a2, a3);
    }
    if (a0) {
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(a0) + g_off_pl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, std::to_string(p0 + 1));
    }
}

void Hook_LevelDiscovery_OnProcessQuery(void* a0, void* a1, void* a2, void* a3) {
    if (a0) {
        int32_t zero = 0;
        std::memcpy(reinterpret_cast<uint8_t*>(a0) + g_off_lvl_disc_page, &zero, sizeof(zero));
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(a0) + g_off_lvl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, "1");
    }
    if (g_orig_lvl_on_query) {
        g_orig_lvl_on_query(a0, a1, a2, a3);
    }
}

void Hook_PlaylistDiscovery_OnProcessQuery(void* a0, void* a1, void* a2, void* a3) {
    if (a0) {
        int32_t zero = 0;
        std::memcpy(reinterpret_cast<uint8_t*>(a0) + g_off_pl_disc_page, &zero, sizeof(zero));
        void* inp = nullptr;
        std::memcpy(&inp, reinterpret_cast<uint8_t*>(a0) + g_off_pl_disc_page_input, sizeof(inp));
        SetInputFieldText(inp, "1");
    }
    if (g_orig_pl_on_query) {
        g_orig_pl_on_query(a0, a1, a2, a3);
    }
}

void Hook_ActionButton_OnPointerClick(void* a0, void* a1, void* a2, void* a3) {
    if (a0 && g_mi_comp_get_go && g_mi_obj_get_name) {
        void* go = Invoke(g_mi_comp_get_go, a0, nullptr);
        if (go) {
            std::string nm = Trim(ReadIl2CppString(Invoke(g_mi_obj_get_name, go, nullptr)));
            if (nm == "Server Selection") {
                int64_t now = NowMs();
                if (now - g_last_action_ms.load() >= 250) {
                    g_last_action_ms.store(now);
                    ApplySourceIndex(g_active_idx.load() + 1, true);
                }
                return;
            } else if (nm == "Next Page") {
                int64_t now = NowMs();
                if (now - g_last_action_ms.load() >= 200) {
                    g_last_action_ms.store(now);
                    StepDiscoveryPage(+1);
                }
                return;
            } else if (nm == "Previous Page") {
                int64_t now = NowMs();
                if (now - g_last_action_ms.load() >= 200) {
                    g_last_action_ms.store(now);
                    StepDiscoveryPage(-1);
                }
                return;
            }
        }
    }
    if (g_orig_action_btn_click) {
        g_orig_action_btn_click(a0, a1, a2, a3);
    }
}

bool LoadIl2CppSymbols(void* handle) {
#define LOAD_SYM(field, sym) \
    g_il2cpp.field = reinterpret_cast<decltype(g_il2cpp.field)>(dlsym(handle, sym)); \
    if (!g_il2cpp.field) { LOGE("Missing symbol: %s", sym); return false; }

    LOAD_SYM(domain_get, "il2cpp_domain_get");
    LOAD_SYM(domain_get_assemblies, "il2cpp_domain_get_assemblies");
    LOAD_SYM(assembly_get_image, "il2cpp_assembly_get_image");
    LOAD_SYM(image_get_name, "il2cpp_image_get_name");
    LOAD_SYM(class_from_name, "il2cpp_class_from_name");
    g_il2cpp.class_get_parent = reinterpret_cast<fn_class_get_parent>(dlsym(handle, "il2cpp_class_get_parent"));
    g_il2cpp.class_get_nested_types = reinterpret_cast<fn_class_get_nested_types>(dlsym(handle, "il2cpp_class_get_nested_types"));
    g_il2cpp.class_get_fields = reinterpret_cast<fn_class_get_fields>(dlsym(handle, "il2cpp_class_get_fields"));
    g_il2cpp.field_get_name = reinterpret_cast<fn_field_get_name>(dlsym(handle, "il2cpp_field_get_name"));
    g_il2cpp.field_get_type = reinterpret_cast<fn_field_get_type>(dlsym(handle, "il2cpp_field_get_type"));
    g_il2cpp.class_get_name = reinterpret_cast<fn_class_get_name>(dlsym(handle, "il2cpp_class_get_name"));
    LOAD_SYM(class_get_method, "il2cpp_class_get_method_from_name");
    LOAD_SYM(class_get_field, "il2cpp_class_get_field_from_name");
    LOAD_SYM(field_get_offset, "il2cpp_field_get_offset");
    g_il2cpp.field_static_get_value = reinterpret_cast<fn_field_static_get_value>(dlsym(handle, "il2cpp_field_static_get_value"));
    g_il2cpp.method_get_param = reinterpret_cast<fn_method_get_param>(dlsym(handle, "il2cpp_method_get_param"));
    g_il2cpp.type_get_name = reinterpret_cast<fn_type_get_name>(dlsym(handle, "il2cpp_type_get_name"));
    LOAD_SYM(string_new, "il2cpp_string_new");
    LOAD_SYM(runtime_invoke, "il2cpp_runtime_invoke");
    LOAD_SYM(thread_attach, "il2cpp_thread_attach");
    g_il2cpp.thread_detach = reinterpret_cast<fn_thread_detach>(dlsym(handle, "il2cpp_thread_detach"));
    LOAD_SYM(object_get_class, "il2cpp_object_get_class");
    LOAD_SYM(class_get_type, "il2cpp_class_get_type");
    LOAD_SYM(type_get_object, "il2cpp_type_get_object");
#undef LOAD_SYM
    return true;
}

void PluginInitThread() {
    LOGI("PluginInitThread started; waiting for libil2cpp.so...");
    void* il2cpp_handle = nullptr;
    for (int i = 0; i < 600; ++i) {
        il2cpp_handle = dlopen("libil2cpp.so", RTLD_NOLOAD);
        if (il2cpp_handle) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    if (!il2cpp_handle || !LoadIl2CppSymbols(il2cpp_handle)) return;

    using fn_gc_heap_size = int64_t (*)();
    auto fn_heap = reinterpret_cast<fn_gc_heap_size>(dlsym(il2cpp_handle, "il2cpp_gc_get_heap_size"));
    if (fn_heap) {
        for (int i = 0; i < 600; ++i) {
            if (fn_heap() > 0) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(1500));

    std::unordered_map<std::string, void*> images;
    for (int attempt = 0; attempt < 400; ++attempt) {
        g_domain = g_il2cpp.domain_get();
        if (g_domain) {
            images.clear();
            size_t count = 0;
            void** asms = g_il2cpp.domain_get_assemblies(g_domain, &count);
            if (asms && count >= 50) {
                for (size_t i = 0; i < count; ++i) {
                    if (!asms[i]) continue;
                    void* img = g_il2cpp.assembly_get_image(asms[i]);
                    if (!img) continue;
                    const char* nm = g_il2cpp.image_get_name(img);
                    if (nm) images[nm] = img;
                }
                if (images.count("AstroDX.Runtime.dll") &&
                    images.count("UnityEngine.UI.dll") &&
                    images.count("Unity.TextMeshPro.dll")) {
                    break;
                }
            }
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    if (!g_domain || !images.count("AstroDX.Runtime.dll")) return;

    std::this_thread::sleep_for(std::chrono::milliseconds(600));
    g_il2cpp.thread_attach(g_domain);
    LOGI("Enumerated %zu IL2CPP assemblies.", images.size());

    auto get_class = [&](const char* dll, const char* ns, const char* name) -> void* {
        auto it = images.find(dll);
        if (it == images.end()) return nullptr;
        return g_il2cpp.class_from_name(it->second, ns, name);
    };
    auto get_method = [&](void* cls, const char* name, int argc) -> void* {
        return cls ? g_il2cpp.class_get_method(cls, name, argc) : nullptr;
    };
    auto get_code = [](void* mi) -> void* {
        return mi ? *reinterpret_cast<void**>(mi) : nullptr;
    };

    void* cls_settings = get_class("AstroDX.Runtime.dll", "AstroDX.GameSettings", "Settings");
    void* cls_cred = get_class("AstroDX.Runtime.dll", "AstroDX.GameSettings", "Credentials");
    void* cls_judge = get_class("AstroDX.Runtime.dll", "AstroDX.GameSettings", "Judgement");
    void* cls_songselect = get_class("AstroDX.Runtime.dll", "AstroDX.GameSettings", "SongSelect");
    void* cls_sc = get_class("AstroDX.Runtime.dll", "AstroDX.GameSettings", "ServerConfiguration");
    g_cls_space_screen = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.Space", "SpaceScreen");
    g_cls_settings_screen = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.SettingsScreen", "SettingsScreen");
    g_cls_action_button = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.Components", "ActionButton");
    g_cls_lvl_grid_item = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.Space.LevelDiscovery", "LevelBrowserGridItem");
    g_cls_level_snapshot = get_class("AstroDX.Server.dll", "AstroDX.Server", "LevelSnapshot");
    g_cls_data_library = get_class("AstroDX.Runtime.dll", "AstroDX.Cache", "DataLibrary");
    g_cls_level = get_class("AstroDX.Runtime.dll", "AstroDX.Cache", "Level");
    g_cls_playlist = get_class("AstroDX.Runtime.dll", "AstroDX.Cache", "Playlist");
    g_cls_home_screen = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.Home", "HomeScreen");
    g_cls_lvl_select_screen = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.LevelSelection", "LevelSelectionScreen");
    g_cls_navigation = get_class("AstroDX.Runtime.dll", "AstroDX.UI.Management", "Navigation");

    void* cls_obj = get_class("UnityEngine.CoreModule.dll", "UnityEngine", "Object");
    void* cls_comp = get_class("UnityEngine.CoreModule.dll", "UnityEngine", "Component");
    void* cls_go = get_class("UnityEngine.CoreModule.dll", "UnityEngine", "GameObject");
    void* cls_tr = get_class("UnityEngine.CoreModule.dll", "UnityEngine", "Transform");
    void* cls_es = get_class("UnityEngine.UI.dll", "UnityEngine.EventSystems", "EventSystem");
    void* cls_tmp = get_class("Unity.TextMeshPro.dll", "TMPro", "TMP_Text");
    void* cls_tmp_input = get_class("Unity.TextMeshPro.dll", "TMPro", "TMP_InputField");

    g_mi_settings_get_default = get_method(cls_settings, "get_Default", 0);
    g_mi_settings_get_cred = get_method(cls_settings, "get_Credentials", 0);
    g_mi_settings_get_judgement = get_method(cls_settings, "get_Judgement", 0);
    g_mi_settings_get_songselect = get_method(cls_settings, "get_SongSelect", 0);
    g_mi_settings_save = get_method(cls_settings, "Save", 0);
    g_mi_settings_screen_get_tab_idx = get_method(g_cls_settings_screen, "get_SelectedGroupIndex", 0);
    g_mi_settings_screen_on_tab_chg = get_method(g_cls_settings_screen, "OnTabGroupSelectionChanged", 1);
    if (g_cls_settings_screen) {
        if (void* f = g_il2cpp.class_get_field(g_cls_settings_screen, "listing"))
            g_off_settings_screen_listing = g_il2cpp.field_get_offset(f);
    }
    void* cls_settings_list = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.SettingsScreen.Listing", "SettingsList");
    g_mi_settings_list_reload = get_method(cls_settings_list, "Reload", 0);
    g_mi_judge_get_music_off = get_method(cls_judge, "get_MusicOffset", 0);
    g_mi_judge_get_judge_off = get_method(cls_judge, "get_JudgementOffset", 0);
    g_mi_songselect_update_groupings = get_method(cls_songselect, "UpdateGroupings", 0);
    g_mi_snap_get_id = get_method(g_cls_level_snapshot, "get_Id", 0);
    g_mi_dl_get_instance = get_method(g_cls_data_library, "get_Instance", 0);
    g_mi_dl_get_playlists = get_method(g_cls_data_library, "get_Playlists", 0);
    g_mi_dl_get_level_metadata = get_method(g_cls_data_library, "get_LevelMetadata", 0);
    g_mi_dl_install_level = get_method(g_cls_data_library, "InstallLevel", 2);
    g_mi_dl_delete_level = get_method(g_cls_data_library, "DeleteLevelWithFiles", 1);
    g_mi_dl_add_playlist = get_method(g_cls_data_library, "AddPlaylist", 1);
    g_mi_dl_save = get_method(g_cls_data_library, "Save", 0);
    if (g_cls_data_library) {
        g_fld_dl_levels_dir = g_il2cpp.class_get_field(g_cls_data_library, "LevelsDirectory");
    }
    g_mi_level_from_rel = get_method(g_cls_level, "FromRelativePath", 1);
    g_mi_level_update = get_method(g_cls_level, "Update", 0);
    g_mi_level_get_diffs = get_method(g_cls_level, "get_Difficulties", 0);
    g_mi_home_on_song_select = get_method(g_cls_home_screen, "OnSongSelectButtonClicked", 0);
    g_mi_lvl_select_select = get_method(g_cls_lvl_select_screen, "Select", 1);
    g_mi_nav_pop = get_method(g_cls_navigation, "Pop", 0);
    g_mi_pl_create_by_name = get_method(g_cls_playlist, "CreateByName", 1);
    g_mi_pl_get_name = get_method(g_cls_playlist, "get_Name", 0);
    g_mi_pl_save = get_method(g_cls_playlist, "Save", 0);
    if (g_cls_playlist) {
        if (void* f = g_il2cpp.class_get_field(g_cls_playlist, "levelIds"))
            g_off_pl_level_ids = g_il2cpp.field_get_offset(f);
    }
    g_mi_sc_create = get_method(cls_sc, "Create", 1);
    g_mi_sc_update_server = get_method(cls_sc, "UpdateServer", 0);
    g_mi_find_objs = get_method(cls_obj, "FindObjectsOfType", 1);
    g_mi_obj_get_name = get_method(cls_obj, "get_name", 0);
    g_mi_comp_get_go = get_method(cls_comp, "get_gameObject", 0);
    g_mi_comp_get_tr = get_method(cls_comp, "get_transform", 0);
    g_mi_go_active_hier = get_method(cls_go, "get_activeInHierarchy", 0);
    g_mi_go_set_active = get_method(cls_go, "SetActive", 1);
    g_mi_tr_get_parent = get_method(cls_tr, "get_parent", 0);
    g_mi_tr_child_count = get_method(cls_tr, "get_childCount", 0);
    g_mi_tr_get_child = get_method(cls_tr, "GetChild", 1);
    g_mi_tr_get_local_scale = get_method(cls_tr, "get_localScale", 0);
    g_mi_tr_set_local_scale = get_method(cls_tr, "set_localScale", 1);
    g_mi_tmp_set_text = get_method(cls_tmp, "set_text", 1);
    g_mi_input_set_text = get_method(cls_tmp_input, "set_text", 1);

    if (cls_cred) {
        if (void* f = g_il2cpp.class_get_field(cls_cred, "selectedServerIndex"))
            g_off_cred_sel_idx = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(cls_cred, "servers"))
            g_off_cred_servers = g_il2cpp.field_get_offset(f);
    }
    if (cls_sc) {
        if (void* f = g_il2cpp.class_get_field(cls_sc, "homepageUrl"))
            g_off_sc_homepage = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(cls_sc, "name"))
            g_off_sc_name = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(cls_sc, "authenticated"))
            g_off_sc_authenticated = g_il2cpp.field_get_offset(f);
    }
    if (g_cls_space_screen) {
        if (void* f = g_il2cpp.class_get_field(g_cls_space_screen, "serverNameText"))
            g_off_space_server_name_text = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(g_cls_space_screen, "_serverConfiguration"))
            g_off_space_server_cfg = g_il2cpp.field_get_offset(f);
    }

    // 1. Unlock Space entry regardless of OS language
    if (void* mi = get_method(cls_cred, "get_CanAccessSpace", 0)) {
        adx_hook::PatchReturnTrue(get_code(mi));
    }
    // 2. Hook Credentials.GetSelectedServer -> return active virtual source
    if (void* mi = get_method(cls_cred, "GetSelectedServer", 0)) {
        adx_hook::InstallInlineHook(get_code(mi), reinterpret_cast<void*>(&Hook_Credentials_GetSelectedServer),
                                    reinterpret_cast<void**>(&g_orig_get_selected_server));
    }
    // 3. Replace SpaceScreen.OnOpenHomepageButtonClicked -> open verification WebView for active source
    if (void* mi = get_method(g_cls_space_screen, "OnOpenHomepageButtonClicked", 0)) {
        adx_hook::InstallInlineHook(get_code(mi), reinterpret_cast<void*>(&Hook_SpaceScreen_OnOpenHomepage), nullptr);
    }
    // 4. Hook ActionButton.OnPointerClick -> Globe ("Server Selection") cycles sources in-game
    if (void* mi = get_method(g_cls_action_button, "OnPointerClick", 1)) {
        adx_hook::InstallInlineHook(get_code(mi), reinterpret_cast<void*>(&Hook_ActionButton_OnPointerClick),
                                    reinterpret_cast<void**>(&g_orig_action_btn_click));
    }
    // 5. Hook EventSystem.Update -> inject multi-source servers & keep Space unlocked (SpaceScreen.OnPush untouched!)
    if (void* mi = get_method(cls_es, "Update", 0)) {
        adx_hook::InstallInlineHook(get_code(mi), reinterpret_cast<void*>(&Hook_EventSystem_Update),
                                    reinterpret_cast<void**>(&g_orig_es_update));
    }
    // 6. Wire pagination arrows, 1-based page input, & reset _page = 0 whenever a new search query is submitted!
    g_cls_lvl_disc = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.Space.LevelDiscovery", "SpaceLevelDiscoveryScreen");
    if (g_cls_lvl_disc) {
        if (void* f = g_il2cpp.class_get_field(g_cls_lvl_disc, "pageInput"))
            g_off_lvl_disc_page_input = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(g_cls_lvl_disc, "_page"))
            g_off_lvl_disc_page = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(g_cls_lvl_disc, "_maxPageCount"))
            g_off_lvl_disc_max_page = g_il2cpp.field_get_offset(f);
        g_mi_lvl_on_page_submit = get_method(g_cls_lvl_disc, "OnPageInputSubmitted", 1);
        if (g_mi_lvl_on_page_submit) {
            adx_hook::InstallInlineHook(get_code(g_mi_lvl_on_page_submit),
                                        reinterpret_cast<void*>(&Hook_LevelDiscovery_OnPageInputSubmitted),
                                        reinterpret_cast<void**>(&g_orig_lvl_on_page_submit));
        }
        g_mi_lvl_on_process_query = get_method(g_cls_lvl_disc, "OnProcessQuery", 1);
        if (g_mi_lvl_on_process_query) {
            adx_hook::InstallInlineHook(get_code(g_mi_lvl_on_process_query),
                                        reinterpret_cast<void*>(&Hook_LevelDiscovery_OnProcessQuery),
                                        reinterpret_cast<void**>(&g_orig_lvl_on_query));
        }

        // Patch SpaceLevelDiscoveryScreen.<SearchLevels>d__13::MoveNext hardcoded page size 10 -> 25 (5x5 full-screen grid!)
        if (g_il2cpp.class_get_nested_types && g_il2cpp.class_get_name) {
            void* niter = nullptr;
            while (void* nested = g_il2cpp.class_get_nested_types(g_cls_lvl_disc, &niter)) {
                const char* nname = g_il2cpp.class_get_name(nested);
                if (nname && std::strstr(nname, "SearchLevels") != nullptr) {
                    void* mi_mn = get_method(nested, "MoveNext", 0);
                    auto* code = reinterpret_cast<uint32_t*>(get_code(mi_mn));
                    if (code) {
                        int lim_idx = -1, off_idx = -1, fdiv_idx = -1;
                        for (int i = 0; i < 320; ++i) {
                            if (lim_idx < 0 && code[i] == 0x52800148u) lim_idx = i; // mov w8, #0xa
                            if (off_idx < 0 && i > 0 && code[i - 1] == 0x0b080908u && code[i] == 0x531f7908u) {
                                off_idx = i; // add w8,w8,w8,lsl#2 ; lsl w8,w8,#1  (page * 10)
                            }
                            if (fdiv_idx < 0 && code[i] == 0x1e249001u) fdiv_idx = i; // fmov s1, #10.0
                        }
                        if (lim_idx >= 0 && off_idx >= 0 && fdiv_idx >= 0) {
                            adx_hook::PatchU32(&code[lim_idx], 0x52800328u);  // mov w8, #25
                            adx_hook::PatchU32(&code[off_idx], 0x0b080908u);  // add w8,w8,w8,lsl#2 -> page * 25
                            adx_hook::PatchU32(&code[fdiv_idx], 0x1e273001u); // fmov s1, #25.0
                            LOGI("Patched SpaceLevelDiscoveryScreen page size 10 -> 25 (5x5 full-screen grid)!");
                        } else {
                            LOGW("SearchLevels MoveNext page-size pattern not found (lim=%d off=%d fdiv=%d)",
                                 lim_idx, off_idx, fdiv_idx);
                        }
                    }
                    break;
                }
            }
        }
    }
    g_cls_pl_disc = get_class("AstroDX.Runtime.dll", "AstroDX.Hub.Space.PlaylistDiscovery", "SpacePlaylistDiscoveryScreen");
    if (g_cls_pl_disc) {
        if (void* f = g_il2cpp.class_get_field(g_cls_pl_disc, "pageInput"))
            g_off_pl_disc_page_input = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(g_cls_pl_disc, "_page"))
            g_off_pl_disc_page = g_il2cpp.field_get_offset(f);
        if (void* f = g_il2cpp.class_get_field(g_cls_pl_disc, "_maxPageCount"))
            g_off_pl_disc_max_page = g_il2cpp.field_get_offset(f);
        g_mi_pl_on_page_submit = get_method(g_cls_pl_disc, "OnPageInputSubmitted", 1);
        if (g_mi_pl_on_page_submit) {
            adx_hook::InstallInlineHook(get_code(g_mi_pl_on_page_submit),
                                        reinterpret_cast<void*>(&Hook_PlaylistDiscovery_OnPageInputSubmitted),
                                        reinterpret_cast<void**>(&g_orig_pl_on_page_submit));
        }
        if (void* mi = get_method(g_cls_pl_disc, "OnProcessQuery", 1)) {
            adx_hook::InstallInlineHook(get_code(mi), reinterpret_cast<void*>(&Hook_PlaylistDiscovery_OnProcessQuery),
                                        reinterpret_cast<void**>(&g_orig_pl_on_query));
        }
    }

    // 7. Resolve LevelSnapshot field offset from LevelBrowserGridItem's parent hierarchy & hook OnClick!
    if (g_cls_lvl_grid_item) {
        if (g_il2cpp.class_get_parent && g_il2cpp.class_get_fields && g_il2cpp.field_get_name && g_il2cpp.field_get_type && g_il2cpp.type_get_name) {
            for (void* cur = g_cls_lvl_grid_item; cur && g_off_grid_item_snapshot == 0; cur = g_il2cpp.class_get_parent(cur)) {
                const char* cname = g_il2cpp.class_get_name ? g_il2cpp.class_get_name(cur) : "?";
                void* iter = nullptr;
                while (void* fld = g_il2cpp.class_get_fields(cur, &iter)) {
                    const char* fname = g_il2cpp.field_get_name(fld);
                    void* ftype = g_il2cpp.field_get_type(fld);
                    char* tname = ftype ? g_il2cpp.type_get_name(ftype) : nullptr;
                    uint32_t foff = g_il2cpp.field_get_offset(fld);
                    if (tname && std::strstr(tname, "LevelSnapshot") != nullptr) {
                        g_off_grid_item_snapshot = foff;
                        LOGI("Resolved LevelBrowserGridItem snapshot field: %s.%s (%s) @ 0x%x",
                             cname ? cname : "?", fname ? fname : "?", tname, foff);
                        break;
                    }
                }
            }
        }
        if (void* mi = get_method(g_cls_lvl_grid_item, "OnClick", 0)) {
            adx_hook::InstallInlineHook(get_code(mi), reinterpret_cast<void*>(&Hook_LevelGridItem_OnClick),
                                        reinterpret_cast<void**>(&g_orig_lvl_item_on_click));
        }
    }

    LOGI("AstroDX Native Space UI + ChartDetail + Collection + OffsetWizard Plugin active!");
}

// --- Native JNI Callbacks from Java UI ---
jstring JNICALL Native_GetLevelsDirectory(JNIEnv* env, jclass) {
    if (!g_domain || !g_il2cpp.thread_attach) return env->NewStringUTF("");
    void* thr = g_il2cpp.thread_attach(g_domain);
    std::string dir = GetDataLibraryLevelsDir();
    if (thr && g_il2cpp.thread_detach) g_il2cpp.thread_detach(thr);
    return env->NewStringUTF(dir.c_str());
}

jstring JNICALL Native_InstallChartToCollection(
        JNIEnv* env, jclass, jstring jLevelDirPath, jstring jFolderName, jstring jCollectionName, jboolean jOverwrite) {
    std::string level_dir_path = JStringToUtf8(env, jLevelDirPath);
    std::string folder_name = JStringToUtf8(env, jFolderName);
    std::string collection_name = JStringToUtf8(env, jCollectionName);
    bool force_overwrite = (jOverwrite == JNI_TRUE);
    if (!g_domain || !g_il2cpp.thread_attach) return env->NewStringUTF("IL2CPP 未就绪");
    void* thr = g_il2cpp.thread_attach(g_domain);
    std::string err = InstallChartToCollectionSync(level_dir_path, folder_name, collection_name, force_overwrite);
    if (thr && g_il2cpp.thread_detach) g_il2cpp.thread_detach(thr);
    return env->NewStringUTF(err.c_str());
}

void JNICALL Native_DeleteLevel(JNIEnv* env, jclass, jstring jFolderName) {
    std::string fn = JStringToUtf8(env, jFolderName);
    if (fn.empty() || !g_domain || !g_il2cpp.thread_attach) return;
    void* thr = g_il2cpp.thread_attach(g_domain);
    DeleteLevelFromLibraryMainThread(fn);
    if (thr && g_il2cpp.thread_detach) g_il2cpp.thread_detach(thr);
}

jboolean JNICALL Native_IsLevelIndexed(JNIEnv* env, jclass, jstring jFolderName) {
    std::string fn = JStringToUtf8(env, jFolderName);
    if (fn.empty() || !g_domain || !g_il2cpp.thread_attach) return JNI_FALSE;
    void* thr = g_il2cpp.thread_attach(g_domain);
    bool ok = IsLevelIndexedWithDifficulties(fn);
    if (thr && g_il2cpp.thread_detach) g_il2cpp.thread_detach(thr);
    return ok ? JNI_TRUE : JNI_FALSE;
}

void JNICALL Native_JumpToLevel(JNIEnv* env, jclass, jstring jFolderName, jstring jCollectionName) {
    std::string fn = JStringToUtf8(env, jFolderName);
    std::string cn = JStringToUtf8(env, jCollectionName);
    if (fn.empty()) return;
    std::lock_guard<std::mutex> lk(g_job_mu);
    g_jump_jobs.push_back(JumpJob{fn, cn, 0, 0});
}

void JNICALL Native_SetDiscoveryPage(JNIEnv*, jclass, jint page0Based) {
    g_pending_set_page.store(page0Based < 0 ? 0 : static_cast<int32_t>(page0Based));
}

void JNICALL Native_ReloadDiscovery(JNIEnv*, jclass) {
    g_pending_reload_discovery.store(true);
}

void JNICALL Native_SwitchSource(JNIEnv*, jclass, jint sourceIndex) {
    g_pending_switch_source.store(static_cast<int32_t>(sourceIndex));
}

jfloatArray JNICALL Native_GetCurrentOffsets(JNIEnv* env, jclass) {
    jfloatArray arr = env->NewFloatArray(2);
    if (!arr) return nullptr;
    jfloat vals[2] = {g_cached_music_offset.load(), g_cached_judge_offset.load()};
    env->SetFloatArrayRegion(arr, 0, 2, vals);
    return arr;
}

void JNICALL Native_ApplyOffsets(JNIEnv*, jclass, jfloat musicSec, jfloat judgeSec) {
    std::lock_guard<std::mutex> lk(g_job_mu);
    g_offset_jobs.push_back(OffsetJob{musicSec, judgeSec});
}

void RegisterJavaBridge(JNIEnv* env) {
    jclass local_cls = env->FindClass("com/astrodx/plugin/SpacePluginBridge");
    if (!local_cls) {
        LOGE("Failed to FindClass com/astrodx/plugin/SpacePluginBridge!");
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        return;
    }
    g_bridge_cls = reinterpret_cast<jclass>(env->NewGlobalRef(local_cls));
    env->DeleteLocalRef(local_cls);

    g_mid_start_adapter = env->GetStaticMethodID(g_bridge_cls, "startLocalAdapter", "()V");
    g_mid_prewarm = env->GetStaticMethodID(g_bridge_cls, "prewarmSource", "(Ljava/lang/String;)V");
    g_mid_open_verify = env->GetStaticMethodID(g_bridge_cls, "openVerifyWebView", "(Ljava/lang/String;)V");
    g_mid_show_toast = env->GetStaticMethodID(g_bridge_cls, "showToast", "(Ljava/lang/String;)V");
    g_mid_open_chart_detail = env->GetStaticMethodID(g_bridge_cls, "openChartDetail", "(I)V");
    g_mid_set_settings_overlay = env->GetStaticMethodID(g_bridge_cls, "setSettingsOverlayVisible", "(Z)V");
    g_mid_set_space_disc_overlay = env->GetStaticMethodID(g_bridge_cls, "setSpaceDiscoveryOverlayVisible", "(Z)V");

    static const JNINativeMethod kNatives[] = {
        {"nativeGetLevelsDirectory", "()Ljava/lang/String;",
         reinterpret_cast<void*>(&Native_GetLevelsDirectory)},
        {"nativeInstallChartToCollection", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)Ljava/lang/String;",
         reinterpret_cast<void*>(&Native_InstallChartToCollection)},
        {"nativeDeleteLevel", "(Ljava/lang/String;)V",
         reinterpret_cast<void*>(&Native_DeleteLevel)},
        {"nativeIsLevelIndexed", "(Ljava/lang/String;)Z",
         reinterpret_cast<void*>(&Native_IsLevelIndexed)},
        {"nativeJumpToLevel", "(Ljava/lang/String;Ljava/lang/String;)V",
         reinterpret_cast<void*>(&Native_JumpToLevel)},
        {"nativeSetDiscoveryPage", "(I)V",
         reinterpret_cast<void*>(&Native_SetDiscoveryPage)},
        {"nativeReloadDiscovery", "()V",
         reinterpret_cast<void*>(&Native_ReloadDiscovery)},
        {"nativeSwitchSource", "(I)V",
         reinterpret_cast<void*>(&Native_SwitchSource)},
        {"nativeGetCurrentOffsets", "()[F",
         reinterpret_cast<void*>(&Native_GetCurrentOffsets)},
        {"nativeApplyOffsets", "(FF)V",
         reinterpret_cast<void*>(&Native_ApplyOffsets)},
    };
    if (env->RegisterNatives(g_bridge_cls, kNatives, sizeof(kNatives) / sizeof(kNatives[0])) != JNI_OK) {
        LOGE("RegisterNatives on SpacePluginBridge failed!");
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    if (g_mid_start_adapter) {
        env->CallStaticVoidMethod(g_bridge_cls, g_mid_start_adapter);
    }
    LOGI("SpacePluginBridge initialized & local adapter server launched.");
}

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    g_vm = vm;
    LOGI("AstroDX libmain.so proxy JNI_OnLoad called!");

    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        RegisterJavaBridge(env);
    }

    void* orig_handle = dlopen("libmain_orig.so", RTLD_NOW);
    if (!orig_handle) {
        LOGE("dlopen(libmain_orig.so) failed: %s", dlerror());
        return JNI_ERR;
    }
    using fn_jni_onload = jint (*)(JavaVM*, void*);
    auto orig_onload = reinterpret_cast<fn_jni_onload>(dlsym(orig_handle, "JNI_OnLoad"));
    if (!orig_onload) return JNI_ERR;

    jint ret = orig_onload(vm, reserved);
    std::thread(PluginInitThread).detach();
    return ret;
}
