#include "VMExceptions.h"
#include "VMModule.h"
#include "array/Arrays.h"
#include "crypto/FAQCipher.h"
#include "crypto/FAQCipherInputStream.h"
#include "crypto/FAQCryptoRegister.h"
#include "crypto/algorithms/keyagreement/ECDH.h"
#include "crypto/algorithms/keyderivationfunction/HKDF.h"
#include "crypto/der/DER.h"
#include "crypto/ec/ECKeys.h"
#include "crypto/keys/FAQSecretKey.h"
#include "io/ByteArrayInputStream.h"
#include "io/ByteArrayOutputStream.h"
#include "io/ByteConvert.h"
#include "io/DataInputStream.h"
#include "io/DataOutputStream.h"
#include "lang/System.h"
#include "util/ByteUtil.h"
#include "util/LzssInputStream.h"
#include "util/Util.h"
#include "protection/IPageProtector.h"
#include "vmcustom/vm_instructions.h"
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
using namespace yzrilyzr_hotpotvm;
using namespace yzrilyzr_io;
using namespace yzrilyzr_array;
using namespace yzrilyzr_lang;
using namespace yzrilyzr_util;
using namespace yzrilyzr_crypto;



static constexpr u_index VM_TAG_LENGTH = 16;
static double profNowMs(){ return std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count(); }
static bool profEnabled(){ const char* e=getenv("HMVM_PROFILE"); return e!=nullptr&&strcmp(e,"1")==0; }
static constexpr u_index VM_KEY_LENGTH = 32;
struct VmmPageEntry {
    u_index plainLen=0;
    ByteArray iv;
    ByteArray tag;
};
static void appendIntBE(ByteArrayOutputStream& out, int32_t v) {
    out.write((int32_t)((v >> 24) & 0xff));
    out.write((int32_t)((v >> 16) & 0xff));
    out.write((int32_t)((v >> 8) & 0xff));
    out.write((int32_t)(v & 0xff));
}
static ByteArray pageAad(const ByteArray& headerAad, int kind, int index, int plainLen) {
    ByteArrayOutputStream out;
    out.writeBytes(headerAad);
    appendIntBE(out, kind);
    appendIntBE(out, index);
    appendIntBE(out, plainLen);
    return out.toByteArray();
}

namespace {
std::mutex gDataKeyCacheMutex;
std::unordered_map<std::string, u_sp<SecureBuffer>> gDataKeyCache;
static std::string dataKeyCacheKey(int64_t buildId, const ByteArray& salt, const ByteArray& info,
                                   const ByteArray& ephDer, const ByteArray& wrapped) {
    std::string k;
    k.append(reinterpret_cast<const char*>(&buildId), sizeof(buildId));
    auto add = [&k](const ByteArray& b) {
        uint32_t len = (uint32_t)b.length;
        k.append(reinterpret_cast<const char*>(&len), sizeof(len));
        k.append(reinterpret_cast<const char*>(b.data()), (size_t)b.length);
    };
    add(salt); add(info); add(ephDer); add(wrapped);
    return k;
}
}  // namespace

/** 读取 vmm 明文 crypto 头，用 VM 内置版本私钥 unwrap 出 dataKey。 */
static ByteArray unwrapDataKey(InputStream& data, ByteArray& headerAadOut,
                               std::vector<VmmPageEntry>& codePages,
                               std::vector<VmmPageEntry>& rodataPages) {
    DataInputStream hdis(data);
    hdis.inputOrder(ByteOrder::BIG_ENDIAN);
    int64_t buildId = hdis.readLong();
    u_index saltLen = (u_index)hdis.readUnsignedByte();
    ByteArray salt(saltLen);
    hdis.readFully(salt);
    u_index infoLen = (u_index)hdis.readUnsignedByte();
    ByteArray info(infoLen);
    hdis.readFully(info);
    ByteArray wrapIv(12);
    hdis.readFully(wrapIv);
    u_index pubLen = (u_index)hdis.readUnsignedShort();
    ByteArray ephDer(pubLen);
    hdis.readFully(ephDer);
    u_index wrappedLen = (u_index)hdis.readUnsignedShort();
    ByteArray wrapped(wrappedLen);
    hdis.readFully(wrapped);

    int codePageCount = (int)hdis.readUnsignedShort();
    int rodataPageCount = (int)hdis.readUnsignedShort();
    auto readPages = [&hdis](int count, std::vector<VmmPageEntry>& out) {
        for (int i = 0; i < count; i++) {
            VmmPageEntry e;
            e.plainLen = (u_index)hdis.readInt();
            e.iv = ByteArray(12);
            hdis.readFully(e.iv);
            e.tag = ByteArray(VM_TAG_LENGTH);
            hdis.readFully(e.tag);
            out.push_back(e);
        }
    };
    readPages(codePageCount, codePages);
    readPages(rodataPageCount, rodataPages);

    ByteArrayOutputStream aadOut;
    DataOutputStream aad(aadOut);
    aad.writeLong(buildId);
    aad.writeByte((int8_t)saltLen);
    aad.write(salt);
    aad.writeByte((int8_t)infoLen);
    aad.write(info);
    aad.write(wrapIv);
    aad.writeShort((int16_t)pubLen);
    aad.write(ephDer);
    aad.flush();
    headerAadOut = aadOut.toByteArray();

    const std::string cacheKey = dataKeyCacheKey(buildId, salt, info, ephDer, wrapped);
    {
        std::lock_guard<std::mutex> lock(gDataKeyCacheMutex);
        auto it = gDataKeyCache.find(cacheKey);
        if (it != gDataKeyCache.end() && it->second != nullptr) {
            ByteArray out(it->second->data().length);
            std::memcpy(out.data(), it->second->data().data(), (size_t)out.length);
            return out;
        }
    }

    u_sp<ASN1Object> pubRoot = ASN1::read(ephDer);
    if (pubRoot == nullptr || pubRoot->child.size() < 2) throw VMModuleException("Invalid wrapped public key");
    u_sp<ECPublicKey> eph = mksp<ECPublicKey>(P256Spec(), pubRoot->child[1]->tlv->value);
    ByteArray priBytes = ByteArray::wrap_ref(
        (int8_t*)VM_PRIVATE_KEY, (u_index)sizeof(VM_PRIVATE_KEY));
    u_sp<ECPrivateKey> pri = mksp<ECPrivateKey>(priBytes);

    double u0 = profEnabled() ? profNowMs() : 0;
    u_sp<FAQKeyAgreementAlgorithm> kx = FAQCryptoRegister::getKeyAgreement("ECDH");
    u_sp<FAQKeyAlgorithm> kxKey = spdc<FAQKeyAlgorithm>(kx);
    kxKey->setKey(*pri);
    ByteArray secret = kx->generateSecret(*eph);
    double u1 = profEnabled() ? profNowMs() : 0;
    u_sp<FAQKeyDerivationFunction> kdf = FAQCryptoRegister::getKdf("HKDFSHA3-256");
    kdf->init(HKDFParameters(secret, (int32_t)VM_KEY_LENGTH, info));
    ByteArray kek = kdf->generate(salt);

    double u2 = profEnabled() ? profNowMs() : 0;
    FAQCipher wc;
    wc.setIV(wrapIv);
    wc.setTagLength(VM_TAG_LENGTH);
    wc.init("AES/GCM/NoPadding", FAQCipher::DECRYPT_MODE, FAQSecretKey(kek));
    wc.updateAAD(headerAadOut);
    ByteArray dataKey = wc.doFinal(wrapped);
    {
        u_sp<SecureBuffer> cached = mksp<SecureBuffer>(dataKey.length);
        std::memcpy(cached->data().data(), dataKey.data(), (size_t)dataKey.length);
        std::lock_guard<std::mutex> lock(gDataKeyCacheMutex);
        gDataKeyCache[cacheKey] = cached;
    }
    if (profEnabled()) System::err.println(String("[PROF] unwrap ecdh=") + (u1 - u0) + "ms hkdf=" + (u2 - u1) + "ms aes=" + (profNowMs() - u2) + "ms");
    return dataKey;
}

/** 读取页密文并生成占位段；真正的解密交给缺页 handler。 */
static ByteArray readEncryptedPages(InputStream& data, int kind, const ByteArray& headerAad,
                                    const std::vector<VmmPageEntry>& entries,
                                    std::vector<u_sp<ModulePage>>& outPages) {
    u_index total = 0;
    for (const auto& e : entries) total += e.plainLen;
    ByteArray placeholder(total);
    for (u_index i = 0; i < (u_index)entries.size(); i++) {
        const VmmPageEntry& e = entries[i];
        u_index encLen = e.plainLen + VM_TAG_LENGTH;
        ByteArray enc(encLen);
        Util::readFully(data, enc);
        u_sp<ModulePage> page = mksp<ModulePage>();
        page->kind = kind;
        page->index = i;
        page->plainLen = e.plainLen;
        page->cipher = enc;
        page->iv = e.iv;
        page->aad = pageAad(headerAad, kind, (int)i, (int)e.plainLen);
        outPages.push_back(page);
    }
    return placeholder;
}

u_sp<VMModule> VMModule::readModule(InputStream& data, const ByteArray* codeIn, const ByteArray* rodataIn) {
    u_sp<FAQCipher> cipher = mksp<FAQCipher>();
    double t0 = profEnabled() ? profNowMs() : 0;
    ByteArray iv(12);
    Util::readFully(data, iv);
    ByteArray headerAad;
    std::vector<VmmPageEntry> codePages, rodataPages;
    ByteArray rawKey = unwrapDataKey(data, headerAad, codePages, rodataPages);
    double t1 = profEnabled() ? profNowMs() : 0;
    u_sp<SecureBuffer> keyBuffer = mksp<SecureBuffer>(rawKey.length);
    System::arraycopy(rawKey, 0, keyBuffer->data(), 0, rawKey.length);
    std::memset(rawKey.data(), 0, (size_t)rawKey.length);
    std::vector<u_sp<ModulePage>> modulePages;
    ByteArray codeBytes = codeIn != nullptr ? *codeIn : readEncryptedPages(data, 0, headerAad, codePages, modulePages);
    ByteArray rodataBytes = rodataIn != nullptr ? *rodataIn : readEncryptedPages(data, 1, headerAad, rodataPages, modulePages);
    FAQSecretKey seckey(keyBuffer->data(), "RAW");
    cipher->setIV(iv);
    cipher->setTagLength(VM_TAG_LENGTH);
    cipher->init("AES/GCM/NoPadding", FAQCipher::DECRYPT_MODE, seckey);
    FAQCipherInputStream cipherStream(data, cipher);
    LzssInputStream lz(cipherStream);
    DataInputStream dis(lz);
    dis.inputOrder(ByteOrder::BIG_ENDIAN);

    u_sp<VMModule> m = mksp<VMModule>();
    m->pages = modulePages;
    m->cryptoHeaderAad = headerAad;
    m->dataKey = keyBuffer;

    // ========== 读取模块头 ==========
    uint32_t magic = dis.readUnsignedInt();
    if (magic != VMI::COMPAT_HASH) {
        throw VMModuleException("This module is not for this vm!");
    }

    m->version = dis.readInt();
    m->flags = dis.readInt();
    m->entry_point = dis.readInt();
    m->unload_entry_point = dis.readInt();
    m->trap_entry = dis.readInt();
    m->name = dis.readUTF();

    // ========== 读取代码段 ==========
    uint32_t code_size = dis.readInt();
    if (codeBytes.length > 0) {
        m->code = Arrays::cast<uint8_t>(const_cast<ByteArray&>(codeBytes));
        // 每页独立加密时 codeBytes 是占位缓冲，HALT 在真实页中，不能在这里校验。
        if (modulePages.empty() && (m->code.length <= 0 || m->code[m->code.length - 1] != VMI::HALT)) {
            throw VMModuleException("Module code corrupted.");
        }
    } else if (code_size > 0) {
        SecureBuffer tmp(code_size);
        dis.readFully(tmp.data());
        m->code = Arrays::cast<uint8_t>(tmp.data());
        if (m->code[m->code.length - 1] != VMI::HALT) {
            throw VMModuleException("Module code corrupted.");
        }
    }

    // ========== 读取 rodata 段 ==========
    uint32_t rodata_size = dis.readInt();
    if (rodataBytes.length > 0) {
        m->rodata = Arrays::cast<uint8_t>(const_cast<ByteArray&>(rodataBytes));
    } else if (rodata_size > 0) {
        SecureBuffer tmp(rodata_size);
        dis.readFully(tmp.data());
        m->rodata = Arrays::cast<uint8_t>(tmp.data());
    }

    // ========== 读取 rw 段 ==========
    uint32_t rw_size = dis.readInt();
    if (rw_size > 0) {
        SecureBuffer tmp(rw_size);
        dis.readFully(tmp.data());
        m->rwdata = Arrays::cast<uint8_t>(tmp.data());
    }

    // ========== 读取 zi 段大小 ==========
    m->zidata_size = dis.readInt();

    // ========== 读取导出表（暂存偏移） ==========
    m->export_count = dis.readInt();
    struct TempExportEntry {
        uint32_t name_offset;
        uint32_t address;
        uint8_t kind;
    };
    std::vector<TempExportEntry> tempExports;
    for (uint32_t i = 0; i < m->export_count; i++) {
        TempExportEntry entry;
        entry.name_offset = dis.readInt();
        entry.address = dis.readInt();
        entry.kind = dis.readByte();
        tempExports.push_back(entry);
    }

    // ========== 读取导入表（暂存偏移） ==========
    m->import_count = dis.readInt();
    struct TempImportEntry {
        uint32_t name_offset;
        uint32_t module_offset;
    };
    std::vector<TempImportEntry> tempImports;
    for (uint32_t i = 0; i < m->import_count; i++) {
        TempImportEntry entry;
        entry.name_offset = dis.readInt();
        entry.module_offset = dis.readInt();
        tempImports.push_back(entry);
    }

    // ========== 读取字符串池 ==========
    uint32_t string_size = dis.readInt();
    ByteArray string_data;
    if (string_size > 0) {
        SecureBuffer tmp(string_size);
        dis.readFully(tmp.data());
        string_data = tmp.data().clone();
    }

    // ========== 读取 rodata 映射表 ==========
    uint32_t map_entry_count = dis.readInt();
    for (uint32_t i = 0; i < map_entry_count; i++) {
        GlobalDataEntry entry;
        entry.type = dis.readByte();
        entry.offset = dis.readInt();
        entry.length = dis.readInt();
        m->rodata_entries.push_back(entry);
    }

    // ========== 读取 rwdata 映射表 ==========
    uint32_t rw_map_entry_count = dis.readInt();
    for (uint32_t i = 0; i < rw_map_entry_count; i++) {
        GlobalDataEntry entry;
        entry.type = dis.readByte();
        entry.offset = dis.readInt();
        entry.length = dis.readInt();
        m->rwdata_entries.push_back(entry);
    }

    // ========== 读取重定位表 ==========
    m->reloc_count = dis.readInt();
    for (uint32_t i = 0; i < m->reloc_count; i++) {
        RelocationEntry reloc;
        reloc.offset = dis.readInt();
        reloc.size = dis.readByte();
        reloc.type = dis.readByte();
        reloc.importEntryIndex = dis.readInt();
        m->relocations.push_back(reloc);
    }

    // ========== 现在解析导出表（使用字符串池） ==========
    for (const auto& temp : tempExports) {
        ExportEntry entry;
        entry.name = readStringFromPool(string_data, temp.name_offset);
        entry.address = temp.address;
        entry.kind = temp.kind;
        m->exports.push_back(entry);
    }

    // ========== 解析导入表（使用字符串池） ==========
    for (const auto& temp : tempImports) {
        ImportEntry entry;
        entry.name = readStringFromPool(string_data, temp.name_offset);
        entry.module_name = (temp.module_offset != 0) ? readStringFromPool(string_data, temp.module_offset) : nullptr;
        entry.resolved = false;
        entry.resolved_addr = 0;
        m->imports.push_back(entry);
    }

    m->is_loaded = false;
    m->convertToNativeByteOrder();
    if (profEnabled()) System::err.println(String("[PROF] readModule unwrap=") + (t1 - t0) + "ms decode=" + (profNowMs() - t1) + "ms name=" + m->name);
    return m;
}



