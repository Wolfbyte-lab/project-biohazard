// Custom Vulkan driver loader via libadrenotools (BSD-2-Clause) for Project Biohazard (RE Engine 2017).
// Supports:
//   - RE2_VK_DRIVER=auto   : Auto-select bundled Mesa Turnip ONLY on Adreno 6xx; System Vulkan on
//                            Adreno 7xx/8xx; on Mali/Immortalis/Xclipse (ARM vendor 0x13B5) auto-pick
//                            an installed custom driver (PanVK preferred) when one exists, else the
//                            bundled PanVK faux123 default when the launcher offers one
//                            (RE2_VK_BUNDLED_PANVK_DIR/LIB/NAME, extracted from APK assets),
//                            else System. The launcher offers the bundled driver on every auto
//                            launch, so the Mali chain is imported > bundled > System: an
//                            imported driver that fails to load/probe falls through to the
//                            bundled driver before System. Explicit selections never reach it.
//   - RE2_VK_DRIVER=turnip : Force bundled Mesa Turnip (libvulkan_turnip.so).
//   - RE2_VK_DRIVER=system : Force stock System Vulkan driver.
//   - RE2_VK_DRIVERS_DIR   : Directory with installed custom drivers (filesDir/drivers); used by
//                            the Mali auto-pick above. Set by the launcher (Re7Activity).
//   - RE2_VK_DRIVER_DIR + RE2_VK_DRIVER_LIB : Load user-imported custom Vulkan driver (.zip/.so)
//                            via libadrenotools with safe automatic fallback to System Vulkan.
//
// Two-stage SELinux-safe GPU detection: /sys/class/kgsl/kgsl-3d0/gpu_model with fallback through
// system libvulkan.so -> vkGetPhysicalDeviceProperties (vendorID == 0x5143).
#include <android/log.h>
#include <dlfcn.h>
#include <dirent.h>
#include <sys/stat.h>
#include <unistd.h>
#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#ifdef RE2_ADRENOTOOLS
#include <adrenotools/driver.h>
#include <vulkan/vulkan.h>
#endif

static void* g_vk_gipa = nullptr;
static char g_vk_summary[256] = "Vulkan driver: System (default)";
static char g_vk_gpu[128] = "unknown";

extern "C" void* re2GetVulkanInstanceProcAddr(void) { return g_vk_gipa; }
extern "C" const char* re2GetVulkanDriverSummary(void) { return g_vk_summary; }
extern "C" const char* re2GetDetectedGpu(void) { return g_vk_gpu; }

static void setSummary(const char* fmt, const char* a, const char* b = "", const char* c = "") {
    std::snprintf(g_vk_summary, sizeof(g_vk_summary), fmt, a ? a : "", b ? b : "", c ? c : "");
    __android_log_print(ANDROID_LOG_INFO, "RE2Recomp", "%s", g_vk_summary);
}

#ifdef RE2_ADRENOTOOLS
/* Pure ICD drivers (e.g. PanVK) export only vk_icd* symbols, not vkGetInstanceProcAddr.
 * The NDK vulkan.h does not declare the ICD negotiation entry points, so declare them here. */
typedef VkResult (*PFN_vk_icdNegotiateLoaderICDInterfaceVersion)(uint32_t* pSupportedVersion);
typedef PFN_vkVoidFunction (*PFN_vk_icdGetInstanceProcAddr)(VkInstance instance, const char* pName);

static bool containsCI(const std::string& s, const char* needle) {
    std::string l, n;
    for (char c : s) l.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    for (const char* p = needle; *p; ++p) n.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(*p))));
    return l.find(n) != std::string::npos;
}

/* Minimal "key": "value" extraction from a tiny driver_info.json (no JSON parser needed). */
static bool jsonStringField(const std::string& json, const char* key, std::string* out) {
    std::string pat = std::string("\"") + key + "\"";
    size_t k = json.find(pat);
    if (k == std::string::npos) return false;
    size_t colon = json.find(':', k + pat.size());
    if (colon == std::string::npos) return false;
    size_t q1 = json.find('"', colon);
    if (q1 == std::string::npos) return false;
    size_t q2 = json.find('"', q1 + 1);
    if (q2 == std::string::npos) return false;
    *out = json.substr(q1 + 1, q2 - q1 - 1);
    return !out->empty();
}

static std::string readWholeFile(const std::string& path, size_t maxBytes = 65536) {
    FILE* fp = std::fopen(path.c_str(), "rb");
    if (!fp) return {};
    std::string data;
    char buf[4096];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof buf, fp)) > 0 && data.size() < maxBytes) {
        data.append(buf, n);
    }
    std::fclose(fp);
    return data;
}

/* Scan <driversDir> for installed custom drivers (one subdir per driver, driver_info.json
 * with "name" + "libraryName"). Prefers a PanVK/Panfrost/Mali-named driver, else the first. */
static bool findInstalledCustomDriver(const char* driversDir, std::string* outDir,
                                      std::string* outLib, std::string* outName) {
    if (!driversDir || !*driversDir) return false;
    DIR* d = opendir(driversDir);
    if (!d) return false;
    std::string firstDir, firstLib, firstName;
    bool haveFirst = false;
    struct dirent* de;
    while ((de = readdir(d)) != nullptr) {
        if (de->d_name[0] == '.') continue;
        std::string sub = std::string(driversDir) + "/" + de->d_name;
        struct stat st{};
        if (stat(sub.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) continue;
        std::string info = readWholeFile(sub + "/driver_info.json");
        if (info.empty()) continue;
        std::string name, lib;
        if (!jsonStringField(info, "name", &name)) name = de->d_name;
        if (!jsonStringField(info, "libraryName", &lib)) continue;
        if (access((sub + "/" + lib).c_str(), R_OK) != 0) continue;
        if (!haveFirst) { firstDir = sub; firstLib = lib; firstName = name; haveFirst = true; }
        if (containsCI(name, "panvk") || containsCI(name, "panfrost") || containsCI(name, "mali")) {
            *outDir = sub; *outLib = lib; *outName = name;
            closedir(d);
            return true;
        }
    }
    closedir(d);
    if (haveFirst) { *outDir = firstDir; *outLib = firstLib; *outName = firstName; return true; }
    return false;
}

/* Marker the launcher reads to warn the user that a custom driver failed to load.
 * Written on custom-driver failure, cleared at the start of every load attempt. */
static void clearDriverFailedMarker(const char* dir) {
    if (!dir || !*dir) return;
    std::string p = std::string(dir) + "/driver_failed.txt";
    std::remove(p.c_str());
}
static void noteCustomDriverFailure(const char* dir, const std::string& reason) {
    if (!dir || !*dir) return;
    std::string p = std::string(dir) + "/driver_failed.txt";
    FILE* f = std::fopen(p.c_str(), "w");
    if (f) { std::fputs(reason.c_str(), f); std::fclose(f); }
}

/* Preflight (2026-12-15, Mali fallback): besides enumerating an adapter, report the
 * device API version and whether VK_EXT_graphics_pipeline_library exists. DXVK 2.6.9
 * creates the logical device itself; if GPL is requested (dxvk.conf) on a driver
 * without the extension, device creation can fail/abort inside DXVK, outside our
 * control. The loader runs BEFORE dxvk.conf is written, so it can gate GPL off via
 * RE2_VK_NO_GPL and let DXVK fall back to regular pipeline compilation instead.
 * Missing extension is logged, never fatal here. */
static bool probeVulkanDriverHasAdapter(void* gipaRaw, std::string* outName = nullptr,
                                        uint32_t* outApiVersion = nullptr,
                                        bool* outHasGpl = nullptr) {
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipaRaw);
    if (!gipa) return false;
    auto createInst = reinterpret_cast<PFN_vkCreateInstance>(gipa(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!createInst) return false;
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    VkInstance inst = VK_NULL_HANDLE;
    if (createInst(&ici, nullptr, &inst) != VK_SUCCESS || !inst) return false;
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(gipa(inst, "vkEnumeratePhysicalDevices"));
    auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(gipa(inst, "vkGetPhysicalDeviceProperties"));
    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(gipa(inst, "vkDestroyInstance"));
    uint32_t count = 0;
    bool ok = enumDevs && enumDevs(inst, &count, nullptr) == VK_SUCCESS && count > 0;
    if (ok && getProps) {
        VkPhysicalDevice dev = VK_NULL_HANDLE;
        uint32_t one = 1;
        if (enumDevs(inst, &one, &dev) == VK_SUCCESS && dev != VK_NULL_HANDLE) {
            VkPhysicalDeviceProperties props{};
            getProps(dev, &props);
            if (outName) *outName = props.deviceName;
            if (outApiVersion) *outApiVersion = props.apiVersion;
            if (outHasGpl) {
                *outHasGpl = false;
                auto enumExt = reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(
                    gipa(inst, "vkEnumerateDeviceExtensionProperties"));
                uint32_t extCount = 0;
                if (enumExt && enumExt(dev, nullptr, &extCount, nullptr) == VK_SUCCESS && extCount > 0) {
                    VkExtensionProperties* list = new VkExtensionProperties[extCount];
                    if (enumExt(dev, nullptr, &extCount, list) == VK_SUCCESS) {
                        for (uint32_t i = 0; i < extCount; ++i) {
                            if (std::strcmp(list[i].extensionName,
                                            "VK_EXT_graphics_pipeline_library") == 0)
                                *outHasGpl = true;
                        }
                    }
                    delete[] list;
                }
            }
        }
    }
    if (destroyInst) destroyInst(inst, nullptr);
    return ok;
}

static std::string readKgslModel() {
    FILE* fp = std::fopen("/sys/class/kgsl/kgsl-3d0/gpu_model", "r");
    if (!fp) return {};
    char buf[128]{};
    size_t n = std::fread(buf, 1, sizeof(buf) - 1, fp);
    std::fclose(fp);
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == ' ')) --n;
    return std::string(buf, n);
}

static std::string querySystemVulkanGpu(uint32_t* outVendorId, uint32_t* outApiVersion) {
    if (outVendorId) *outVendorId = 0;
    if (outApiVersion) *outApiVersion = 0;
    void* sysVk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!sysVk) return {};
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(sysVk, "vkGetInstanceProcAddr"));
    std::string name;
    if (gipa) {
        auto createInst = reinterpret_cast<PFN_vkCreateInstance>(gipa(VK_NULL_HANDLE, "vkCreateInstance"));
        if (createInst) {
            VkApplicationInfo app{};
            app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
            app.apiVersion = VK_API_VERSION_1_1;
            VkInstanceCreateInfo ici{};
            ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
            ici.pApplicationInfo = &app;
            VkInstance inst = VK_NULL_HANDLE;
            if (createInst(&ici, nullptr, &inst) == VK_SUCCESS && inst) {
                auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(gipa(inst, "vkEnumeratePhysicalDevices"));
                auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(gipa(inst, "vkGetPhysicalDeviceProperties"));
                auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(gipa(inst, "vkDestroyInstance"));
                uint32_t count = 1;
                VkPhysicalDevice dev = VK_NULL_HANDLE;
                if (enumDevs && getProps && enumDevs(inst, &count, &dev) == VK_SUCCESS && count > 0 && dev) {
                    VkPhysicalDeviceProperties props{};
                    getProps(dev, &props);
                    if (outVendorId) *outVendorId = props.vendorID;
                    if (outApiVersion) *outApiVersion = props.apiVersion;
                    name = props.deviceName;
                }
                if (destroyInst) destroyInst(inst, nullptr);
            }
        }
    }
    dlclose(sysVk);
    return name;
}

/* System-driver preflight (2026-12-15, Mali stock): every System return path used
 * to skip probing entirely, so DXVK met the stock Mali driver unannounced and any
 * failure happened inside DXVK's VkInstance/VkDevice creation (its source is not in
 * this repo -- third_party in CI -- so we cannot filter extensions/features there
 * without a blind prepare-script patch). What we control: enumerate device
 * extensions (vkEnumerateDeviceExtensionProperties) and features
 * (vkGetPhysicalDeviceFeatures2, Vulkan 1.1+ core) BEFORE DXVK starts, log exactly
 * what is missing, mark RE2_VK_SYSTEM=1 so android_main emits the System dxvk.conf
 * keys, and gate GPL off (RE2_VK_NO_GPL) when VK_EXT_graphics_pipeline_library is
 * absent. Missing optional items are logged, never fatal here; this does NOT prove
 * stock Mali will open the game. Kill-switch: RE2_VK_PREFLIGHT=0. */
static void probeSystemDriverPreflight() {
    setenv("RE2_VK_SYSTEM", "1", 1);
    const char* ks = std::getenv("RE2_VK_PREFLIGHT");
    if (ks && *ks && std::atoi(ks) == 0) return;
    void* sysVk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!sysVk) {
        const char* dle = dlerror();
        __android_log_print(ANDROID_LOG_ERROR, "RE2Recomp",
            "System Vulkan preflight: dlopen(libvulkan.so) failed: %s", dle ? dle : "?");
        std::fprintf(stderr, "[vk-preflight] dlopen(libvulkan.so) failed: %s\n", dle ? dle : "?");
        std::fflush(stderr);
        return;
    }
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(sysVk, "vkGetInstanceProcAddr"));
    auto createInst = gipa ? reinterpret_cast<PFN_vkCreateInstance>(gipa(VK_NULL_HANDLE, "vkCreateInstance")) : nullptr;
    if (!createInst) { dlclose(sysVk); return; }
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    VkInstance inst = VK_NULL_HANDLE;
    VkResult instRes = createInst(&ici, nullptr, &inst);
    if (instRes != VK_SUCCESS || !inst) {
        __android_log_print(ANDROID_LOG_ERROR, "RE2Recomp",
            "System Vulkan preflight: vkCreateInstance VkResult=%d", (int)instRes);
        std::fprintf(stderr, "[vk-preflight] vkCreateInstance VkResult=%d\n", (int)instRes);
        std::fflush(stderr);
        dlclose(sysVk);
        return;
    }
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(gipa(inst, "vkEnumeratePhysicalDevices"));
    auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(gipa(inst, "vkGetPhysicalDeviceProperties"));
    auto enumExt = reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(gipa(inst, "vkEnumerateDeviceExtensionProperties"));
    auto getFeat2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(gipa(inst, "vkGetPhysicalDeviceFeatures2"));
    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(gipa(inst, "vkDestroyInstance"));
    uint32_t count = 1;
    VkPhysicalDevice dev = VK_NULL_HANDLE;
    VkResult enumRes = (enumDevs && getProps) ? enumDevs(inst, &count, &dev) : VK_ERROR_INITIALIZATION_FAILED;
    if (enumRes != VK_SUCCESS || !dev) {
        __android_log_print(ANDROID_LOG_ERROR, "RE2Recomp",
            "System Vulkan preflight: vkEnumeratePhysicalDevices VkResult=%d count=%u",
            (int)enumRes, count);
        std::fprintf(stderr, "[vk-preflight] vkEnumeratePhysicalDevices VkResult=%d count=%u\n",
                     (int)enumRes, count);
        std::fflush(stderr);
    }
    if (enumRes == VK_SUCCESS && dev) {
        VkPhysicalDeviceProperties props{};
        getProps(dev, &props);
        { char vb[16]; std::snprintf(vb, sizeof vb, "0x%04x", props.vendorID);
          setenv("RE2_VK_VENDOR_ID", vb, 1); } /* android_main gates System+Mali (0x13B5) keys on this */
        static const char* kWatchExt[] = {
            "VK_EXT_graphics_pipeline_library", "VK_KHR_dynamic_rendering",
            "VK_KHR_synchronization2", "VK_KHR_timeline_semaphore",
            "VK_EXT_robustness2", "VK_KHR_fragment_shading_rate",
            "VK_EXT_swapchain_maintenance1", "VK_KHR_present_wait",
        };
        bool present[sizeof(kWatchExt) / sizeof(kWatchExt[0])] = {};
        uint32_t extCount = 0;
        if (enumExt && enumExt(dev, nullptr, &extCount, nullptr) == VK_SUCCESS && extCount > 0) {
            VkExtensionProperties* list = new VkExtensionProperties[extCount];
            if (enumExt(dev, nullptr, &extCount, list) == VK_SUCCESS) {
                for (uint32_t i = 0; i < extCount; ++i)
                    for (size_t w = 0; w < sizeof(kWatchExt) / sizeof(kWatchExt[0]); ++w)
                        if (std::strcmp(list[i].extensionName, kWatchExt[w]) == 0) present[w] = true;
            }
            delete[] list;
        }
        std::string missing;
        for (size_t w = 0; w < sizeof(kWatchExt) / sizeof(kWatchExt[0]); ++w)
            if (!present[w]) { missing += missing.empty() ? "" : ","; missing += kWatchExt[w]; }
        if (!present[0]) setenv("RE2_VK_NO_GPL", "1", 1);
        /* Features2 chain only for core versions the device actually reports. */
        std::string missingFeat;
        if (getFeat2) {
            VkPhysicalDeviceVulkan11Features f11{};
            f11.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES;
            VkPhysicalDeviceVulkan12Features f12{};
            f12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
            VkPhysicalDeviceVulkan13Features f13{};
            f13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
            VkPhysicalDeviceFeatures2 feat{};
            feat.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
            void** tail = &feat.pNext;
            if (props.apiVersion >= VK_MAKE_API_VERSION(0, 1, 1, 0)) { *tail = &f11; tail = &f11.pNext; }
            if (props.apiVersion >= VK_MAKE_API_VERSION(0, 1, 2, 0)) { *tail = &f12; tail = &f12.pNext; }
            if (props.apiVersion >= VK_MAKE_API_VERSION(0, 1, 3, 0)) { *tail = &f13; tail = &f13.pNext; }
            getFeat2(dev, &feat);
            auto note = [&missingFeat](const char* n, VkBool32 v) {
                if (!v) { missingFeat += missingFeat.empty() ? "" : ","; missingFeat += n; }
            };
            if (props.apiVersion >= VK_MAKE_API_VERSION(0, 1, 1, 0)) {
                note("multiview", f11.multiview);
                note("storageBuffer16BitAccess", f11.storageBuffer16BitAccess);
            }
            if (props.apiVersion >= VK_MAKE_API_VERSION(0, 1, 2, 0)) {
                note("bufferDeviceAddress", f12.bufferDeviceAddress);
                note("descriptorIndexing", f12.descriptorIndexing);
                note("timelineSemaphore", f12.timelineSemaphore);
                note("shaderFloat16", f12.shaderFloat16);
                note("storageBuffer8BitAccess", f12.storageBuffer8BitAccess);
                note("hostQueryReset", f12.hostQueryReset);
            }
            if (props.apiVersion >= VK_MAKE_API_VERSION(0, 1, 3, 0)) {
                note("dynamicRendering", f13.dynamicRendering);
                note("synchronization2", f13.synchronization2);
            }
        }
        __android_log_print(ANDROID_LOG_WARN, "RE2Recomp",
            "System Vulkan preflight: '%s' api=%u.%u exts=%u missing_ext=[%s] missing_feat=[%s]%s",
            props.deviceName, VK_API_VERSION_MAJOR(props.apiVersion),
            VK_API_VERSION_MINOR(props.apiVersion), extCount,
            missing.empty() ? "none" : missing.c_str(),
            missingFeat.empty() ? "none" : missingFeat.c_str(),
            present[0] ? "" : " GPL gated off via RE2_VK_NO_GPL");
        std::fprintf(stderr,
            "[vk-preflight] System Vulkan preflight: '%s' api=%u.%u exts=%u missing_ext=[%s] missing_feat=[%s]%s\n",
            props.deviceName, VK_API_VERSION_MAJOR(props.apiVersion),
            VK_API_VERSION_MINOR(props.apiVersion), extCount,
            missing.empty() ? "none" : missing.c_str(),
            missingFeat.empty() ? "none" : missingFeat.c_str(),
            present[0] ? "" : " GPL gated off via RE2_VK_NO_GPL");
        std::fflush(stderr);
    }
    if (destroyInst) destroyInst(inst, nullptr);
    dlclose(sysVk);
}

static bool isTurnipAutoGpu(const std::string& raw, uint32_t vendorId, uint32_t sysApiVersion) {
    if (vendorId != 0 && vendorId != 0x5143) return false; // 0x5143 = Qualcomm
    std::string lower;
    lower.reserve(raw.size());
    for (char c : raw) lower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    size_t pos = lower.find("adreno");
    if (pos == std::string::npos) return false;
    pos += 6;
    while (pos < lower.size() && !std::isdigit(static_cast<unsigned char>(lower[pos]))) ++pos;
    if (pos >= lower.size()) return false;
    if (lower[pos] == '6') return true; // Adreno 6xx: always Auto-Turnip
    /* Adreno 7xx shipping legacy Vulkan < 1.3 (e.g. Samsung Tab S8 / S22 Adreno 730 on Qualcomm
     * 512.615.98 Vulkan 1.1.128) suffers severe RE Engine post-process corruption on stock driver;
     * bundled Mesa Turnip provides Vulkan 1.4+ and clean rendering. Adreno 7xx >= 1.3 and 8xx
     * (e.g. Odin 3 Adreno 830) stay on System Vulkan. */
    if (lower[pos] == '7' && sysApiVersion > 0 && sysApiVersion < VK_MAKE_API_VERSION(0, 1, 3, 0))
        return true;
    return false;
}
#endif

extern "C" void re2LoadCustomVulkanDriver(const char* tempDir) {
#ifdef RE2_ADRENOTOOLS
    clearDriverFailedMarker(tempDir);
    const char* turboEnv = std::getenv("RE2_ADRENO_TURBO");
    if (turboEnv && std::atoi(turboEnv) != 0) {
        adrenotools_set_turbo(true);
        __android_log_print(ANDROID_LOG_INFO, "RE2Recomp", "Adreno turbo clocks enabled (adrenotools_set_turbo)");
    }
    uint32_t vendorId = 0, sysApiVersion = 0;
    std::string detectedGpu = readKgslModel();
    std::string vkGpu = querySystemVulkanGpu(&vendorId, &sysApiVersion);
    if (detectedGpu.empty()) detectedGpu = vkGpu;
    if (!detectedGpu.empty()) std::snprintf(g_vk_gpu, sizeof(g_vk_gpu), "%s", detectedGpu.c_str());

    Dl_info dli{};
    if (!dladdr(reinterpret_cast<const void*>(&re2LoadCustomVulkanDriver), &dli) || !dli.dli_fname) return;
    std::string hooks(dli.dli_fname);
    auto slash = hooks.rfind('/');
    if (slash == std::string::npos) return;
    hooks.resize(slash + 1);

    std::string drvDir, drvLib;
    const char* extDir = std::getenv("RE2_VK_DRIVER_DIR");
    const char* extLib = std::getenv("RE2_VK_DRIVER_LIB");
    const char* extName = std::getenv("RE2_VK_DRIVER_NAME");
    bool isCustom = (extDir && *extDir && extLib && *extLib);
    std::string customName = (extName && *extName) ? extName : "";
    bool maliAutoPick = false;
    bool bundledPanVk = false;
    /* Bundled fallback candidate (auto + Mali + imported primary): if
     * the imported driver fails to load/probe, try this before System. */
    std::string fbDir, fbLib, fbName;
    bool haveBundledFallback = false;
    bool bundledFallbackUsed = false;
    std::string importedFailureReason;

    if (isCustom) {
        drvDir = extDir;
        drvLib = extLib;
    } else {
        const char* mode = std::getenv("RE2_VK_DRIVER");
        if (!mode || !*mode) mode = "auto";
        if (std::strcmp(mode, "system") == 0) {
            probeSystemDriverPreflight();
            setSummary("Vulkan driver: System (manual, gpu='%s')", detectedGpu.c_str());
            return;
        }
        /* Mali auto-pick: on ARM GPUs (vendor 0x13B5) the stock driver does not run the
         * game, so in auto mode use an installed custom driver (PanVK preferred) when
         * one exists. Explicit "turnip"/"system" modes are never overridden. */
        if (std::strcmp(mode, "auto") == 0 && vendorId == 0x13B5) {
            /* Bundled PanVK faux123, offered by the launcher on every
             * auto launch: primary with no imported driver, fallback
             * when an imported driver fails to load/probe. */
            const char* bDir = std::getenv("RE2_VK_BUNDLED_PANVK_DIR");
            const char* bLib = std::getenv("RE2_VK_BUNDLED_PANVK_LIB");
            const char* bName = std::getenv("RE2_VK_BUNDLED_PANVK_NAME");
            bool haveBundled = bDir && *bDir && bLib && *bLib
                && access((std::string(bDir) + "/" + bLib).c_str(), R_OK) == 0;
            const char* drvRoot = std::getenv("RE2_VK_DRIVERS_DIR");
            std::string fDir, fLib, fName;
            if (findInstalledCustomDriver(drvRoot, &fDir, &fLib, &fName)) {
                drvDir = fDir;
                drvLib = fLib;
                customName = fName;
                isCustom = true;
                maliAutoPick = true;
                __android_log_print(ANDROID_LOG_INFO, "RE2Recomp",
                    "Mali auto-pick: custom driver '%s' (%s)", fName.c_str(), fLib.c_str());
                if (haveBundled
                    && std::string(bDir) + "/" + bLib != fDir + "/" + fLib) {
                    fbDir = bDir;
                    fbLib = bLib;
                    fbName = (bName && *bName) ? bName : "PanVK faux123 (bundled)";
                    haveBundledFallback = true;
                }
            } else if (haveBundled) {
                drvDir = bDir;
                drvLib = bLib;
                customName = (bName && *bName) ? bName : "PanVK faux123 (bundled)";
                isCustom = true;
                maliAutoPick = true;
                bundledPanVk = true;
                __android_log_print(ANDROID_LOG_INFO, "RE2Recomp",
                    "Mali auto-pick: bundled PanVK default '%s' (%s, no imported driver)",
                    customName.c_str(), bLib);
            }
        }
        if (!isCustom) {
            std::string bundled = hooks + "libvulkan_turnip.so";
            if (access(bundled.c_str(), R_OK) != 0) {
                probeSystemDriverPreflight();
                setSummary("Vulkan driver: System (no bundled Turnip, gpu='%s')", detectedGpu.c_str());
                return;
            }
            if (std::strcmp(mode, "turnip") == 0) {
                drvDir = hooks;
                drvLib = "libvulkan_turnip.so";
            } else {
                if (!isTurnipAutoGpu(detectedGpu, vendorId, sysApiVersion)) {
                    if (vendorId == 0x13B5) {
                        probeSystemDriverPreflight();
                        setSummary("Vulkan driver: System (auto, Mali gpu='%s', no custom driver installed)", detectedGpu.c_str());
                    } else {
                        probeSystemDriverPreflight();
                        setSummary("Vulkan driver: System (auto, gpu='%s')", detectedGpu.c_str());
                    }
                    return;
                }
                drvDir = hooks;
                drvLib = "libvulkan_turnip.so";
            }
        }
    }

    if (!drvDir.empty() && drvDir.back() != '/') drvDir += '/';
    auto resolveGipa = [](void* handle) -> void* {
        void* fn = dlsym(handle, "vkGetInstanceProcAddr");
        if (fn) return fn;
        /* Pure ICD drivers (PanVK) export only vk_icd* symbols. Negotiate the ICD
         * loader interface and use vk_icdGetInstanceProcAddr as the entry point. */
        auto negotiate = reinterpret_cast<PFN_vk_icdNegotiateLoaderICDInterfaceVersion>(
            dlsym(handle, "vk_icdNegotiateLoaderICDInterfaceVersion"));
        auto icdGipa = reinterpret_cast<PFN_vk_icdGetInstanceProcAddr>(
            dlsym(handle, "vk_icdGetInstanceProcAddr"));
        if (negotiate && icdGipa) {
            uint32_t icdVer = 5;
            if (negotiate(&icdVer) == VK_SUCCESS && icdVer >= 2) {
                __android_log_print(ANDROID_LOG_INFO, "RE2Recomp",
                    "Vulkan driver: loaded via ICD interface (version %u)", icdVer);
                return reinterpret_cast<void*>(icdGipa);
            }
        }
        return nullptr;
    };

    void* h = nullptr;
    void* fn = nullptr;
    std::string devName;
    uint32_t devApiVersion = 0;
    bool devHasGpl = false;
    bool probed = false;
    /* Load+probe the current drvDir/drvLib candidate: adrenotools
     * first, then (custom drivers only) a direct dlopen ICD fallback. */
    auto tryLoadCandidate = [&]() -> bool {
        const int attempts = isCustom ? 2 : 1;
        for (int attempt = 0; attempt < attempts; ++attempt) {
            if (attempt == 0) {
                h = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM,
                    tempDir && *tempDir ? tempDir : nullptr, hooks.c_str(), drvDir.c_str(), drvLib.c_str(), nullptr, nullptr);
            } else {
                /* ICD fallback: adrenotools returned a handle but it did not resolve/probe
                 * (or returned null). Try the library directly before giving up. */
                std::string fullPath = drvDir + drvLib;
                h = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_LOCAL);
                if (!h) {
                    const char* err = dlerror();
                    __android_log_print(ANDROID_LOG_WARN, "RE2Recomp",
                        "Vulkan driver: direct dlopen fallback failed for %s: %s",
                        fullPath.c_str(), err ? err : "unknown error");
                }
            }
            if (!h) continue;
            fn = resolveGipa(h);
            devName.clear();
            devApiVersion = 0;
            devHasGpl = false;
            if (fn && probeVulkanDriverHasAdapter(fn, &devName, &devApiVersion, &devHasGpl)) {
                return true;
            }
            __android_log_print(ANDROID_LOG_WARN, "RE2Recomp",
                "Vulkan driver: attempt %d for %s did not resolve/probe an adapter", attempt, drvLib.c_str());
            dlclose(h);
            h = nullptr;
            fn = nullptr;
        }
        return false;
    };
    probed = tryLoadCandidate();
    if (!probed && haveBundledFallback) {
        /* Imported > bundled > System: the imported auto-pick failed
         * to load/probe, so try the bundled PanVK before System. The
         * failure marker is written either way (below) so the user
         * still learns their imported driver is broken. */
        importedFailureReason = "custom driver '"
            + (customName.empty() ? drvLib : customName)
            + "' failed to load/probe via adrenotools and direct ICD fallback (gpu='"
            + detectedGpu + "')";
        __android_log_print(ANDROID_LOG_WARN, "RE2Recomp",
            "Mali auto-pick: imported driver '%s' failed probe; trying bundled PanVK '%s' before System",
            customName.c_str(), fbName.c_str());
        drvDir = fbDir;
        if (!drvDir.empty() && drvDir.back() != '/') drvDir += '/';
        drvLib = fbLib;
        customName = fbName;
        bundledPanVk = true;
        bundledFallbackUsed = true;
        probed = tryLoadCandidate();
    }

    if (probed) {
        std::string devLower;
        for (char c : devName) devLower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
        if (!isCustom && devLower.find("turnip") == std::string::npos) {
            dlclose(h);
            probeSystemDriverPreflight();
            setSummary("Vulkan driver: System fallback (Turnip hook fell back to '%s', gpu='%s')",
                devName.empty() ? drvLib.c_str() : devName.c_str(), detectedGpu.c_str());
            return;
        }
        g_vk_gipa = fn;
        /* Graceful degradation, never abort: no GPL extension -> tell android_main
         * (which writes dxvk.conf after this) to emit enableGraphicsPipelineLibrary
         * = False. Async stays on. This does not make a stock Mali driver run the
         * game; it only removes one avoidable device-creation failure mode. */
        if (!devHasGpl) {
            setenv("RE2_VK_NO_GPL", "1", 1);
            __android_log_print(ANDROID_LOG_WARN, "RE2Recomp",
                "Vulkan preflight: '%s' api=%u.%u has no VK_EXT_graphics_pipeline_library; "
                "GPL disabled via RE2_VK_NO_GPL (regular pipeline compile fallback)",
                devName.c_str(), VK_API_VERSION_MAJOR(devApiVersion),
                VK_API_VERSION_MINOR(devApiVersion));
        } else {
            __android_log_print(ANDROID_LOG_INFO, "RE2Recomp",
                "Vulkan preflight: '%s' api=%u.%u GPL extension present",
                devName.c_str(), VK_API_VERSION_MAJOR(devApiVersion),
                VK_API_VERSION_MINOR(devApiVersion));
        }
        if (isCustom) {
            std::string full = drvDir + drvLib;
            if (bundledFallbackUsed) {
                noteCustomDriverFailure(tempDir, importedFailureReason
                    + "; using bundled PanVK fallback");
                setSummary("Vulkan driver: Bundled '%s' (fallback after imported probe failure, %s, gpu='%s')",
                    customName.empty() ? drvLib.c_str() : customName.c_str(),
                    full.c_str(), detectedGpu.c_str());
            } else if (bundledPanVk) {
                setSummary("Vulkan driver: Bundled '%s' (Mali auto-pick default, %s, gpu='%s')",
                    customName.empty() ? drvLib.c_str() : customName.c_str(),
                    full.c_str(), detectedGpu.c_str());
            } else if (maliAutoPick) {
                setSummary("Vulkan driver: Custom '%s' (Mali auto-pick, %s, gpu='%s')",
                    customName.empty() ? drvLib.c_str() : customName.c_str(),
                    full.c_str(), detectedGpu.c_str());
            } else {
                setSummary("Vulkan driver: Custom '%s' (%s, gpu='%s')",
                    customName.empty() ? drvLib.c_str() : customName.c_str(),
                    full.c_str(), detectedGpu.c_str());
            }
        } else {
            setSummary("Vulkan driver: Mesa Turnip ('%s', gpu='%s')",
                devName.empty() ? drvLib.c_str() : devName.c_str(), detectedGpu.c_str());
        }
    } else if (isCustom) {
        std::string reason = std::string(bundledPanVk ? "bundled driver '" : "custom driver '")
            + (customName.empty() ? drvLib : customName) +
            "' failed to load/probe via adrenotools and direct ICD fallback (gpu='" + detectedGpu + "')";
        if (bundledFallbackUsed)
            reason = importedFailureReason + "; bundled fallback also failed: " + reason;
        noteCustomDriverFailure(tempDir, reason);
        probeSystemDriverPreflight();
        setSummary("Vulkan driver: CUSTOM DRIVER FAILED, using System (%s, gpu='%s')", drvLib.c_str(), detectedGpu.c_str());
    } else {
        probeSystemDriverPreflight();
        setSummary("Vulkan driver: System fallback (adrenotools failed for %s, gpu='%s')", drvLib.c_str(), detectedGpu.c_str());
    }
#else
    (void)tempDir;
    setSummary("Vulkan driver: System (libadrenotools disabled)", "");
#endif
}
