package bh.box.plugin.pyspider;

import com.github.catvod.Init;
import com.github.catvod.utils.Io;
import com.github.catvod.utils.LOG;
import com.github.catvod.utils.Path;

import org.json.JSONObject;

import java.io.File;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Chaquopy Python 运行时资源提取器。
 *
 * 从插件已提取的 assets 目录（filesDir/plugins/{id}/assets/chaquopy/）读取 Chaquopy 资源，
 * 处理增量更新后复制到 filesDir/chaquopy/，并解压 .imy 文件供 LitePlatform 使用。
 *
 * 调用时机：在 Loader.init() 中 Python.start() 之前调用。
 */
public class ChaquopyExtractor {

    private static final String PLUGIN_ID = "bh.box.plugin.pyspider";

    private static final String[] EXTRACT_IMYS = {
            "app.imy", "requirements-common.imy",
            "requirements-arm64-v8a.imy", "stdlib-arm64-v8a.imy"
    };

    /**
     * 提取 Chaquopy 资源，确保 filesDir/chaquopy/ 目录就绪。
     *
     * @return true 表示提取成功或已就绪
     */
    public static boolean ensureExtracted() {
        try {
            File chaquopyDir = new File(Path.getSystemFilesDir(), "chaquopy");
            File assetsChaquopyDir = new File(
                    Path.getSystemFilesDir(), "plugins/" + PLUGIN_ID + "/assets/chaquopy");

            LOG.d("PySpider", "Chaquopy 资源提取中...");
            // 目录未就绪（首次/被清理）走全量提取；已就绪也要继续执行 build.json 增量比对，
            // 否则插件更新后 Python 源（app.imy）永远停留在旧版
            if (!isChaquopyReady(chaquopyDir)) {
                LOG.d("PySpider", "Chaquopy 提取目录: " + chaquopyDir.getAbsolutePath());

                if (!assetsChaquopyDir.exists()) {
                    LOG.e("PySpider", "Chaquopy assets 目录不存在: " + assetsChaquopyDir.getAbsolutePath());
                    return false;
                }

                chaquopyDir.mkdirs();
            }

            if (!assetsChaquopyDir.exists()) {
                LOG.e("PySpider", "Chaquopy assets 目录不存在: " + assetsChaquopyDir.getAbsolutePath());
                return false;
            }

            // 增量更新：以插件 assets 里当前 APK 的 build.json 为基准（不是 files/chaquopy 里的旧副本），
            // 与 SharedPreferences 中上次复制的 hash 比对，hash 变了就重新复制
            String buildJsonStr = Io.read(new File(assetsChaquopyDir, "build.json"));
            if (buildJsonStr.isEmpty()) {
                LOG.e("PySpider", "build.json 为空");
                return false;
            }
            // build.json 是 Platform 启动的输入（python_version/asset 哈希清单），始终用当前 APK 版本覆盖
            Io.copy(new File(assetsChaquopyDir, "build.json"), new File(chaquopyDir, "build.json"));

            JSONObject buildJson = new JSONObject(buildJsonStr);
            JSONObject assetsMap = buildJson.getJSONObject("assets");

            java.util.Iterator<String> keys = assetsMap.keys();
            while (keys.hasNext()) {
                String assetPath = keys.next();
                String hash = assetsMap.getString(assetPath);
                File destFile = new File(chaquopyDir, assetPath);

                // 直接实测 dest 内容 sha1（不信任 SP 记录）：SP 与 dest 失同步（如复制中途被打断、
                // 旧版本缺陷记录了 hash 但 imy 是旧的）时也能自愈
                if (destFile.exists() && hash.equals(sha1(destFile))) continue;

                File srcFile = new File(assetsChaquopyDir, assetPath);
                if (srcFile.exists()) {
                    destFile.getParentFile().mkdirs();
                    Io.copy(srcFile, destFile);
                }
            }

            // 解压 .imy 文件；内容更新时必须清对应解压目录的 __pycache__——
            // AssetFinder 的 pyc 以 zip entry mtime 校验，跨构建 mtime 不变会导致旧 pyc 永久命中
            for (String imyName : EXTRACT_IMYS) {
                if (extractImyContents(chaquopyDir, imyName)) {
                    Io.delete(new File(chaquopyDir, imyName.replace(".imy", "")));
                }
            }

            return true;
        } catch (Exception e) {
            LOG.e("PySpider", "Chaquopy 资源提取失败: " + e.getMessage());
            return false;
        }
    }

    /** 文件内容 sha1（与 build.json 的 assets hash 同算法，实测比对用） */
    private static String sha1(File file) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
        try (java.io.InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) > 0) digest.update(buffer, 0, count);
        }
        StringBuilder out = new StringBuilder();
        for (byte b : digest.digest()) out.append(String.format("%02x", b));
        return out.toString();
    }

    /** 快速判断 chaquopy 目录是否已就绪（核心 .imy 文件和解压目录都存在） */
    private static boolean isChaquopyReady(File chaquopyDir) {
        if (!chaquopyDir.exists()) return false;
        if (!new File(chaquopyDir, "build.json").exists()) return false;
        for (String imyName : EXTRACT_IMYS) {
            File imyFile = new File(chaquopyDir, imyName);
            if (!imyFile.exists()) return false;
            String dirName = imyName.replace(".imy", "");
            if (!new File(chaquopyDir, dirName).exists()) return false;
        }
        return true;
    }

    /** 解压 .imy 文件（ZIP 格式）到同名目录；按 entry 内容实测变化重写，返回是否有更新 */
    private static boolean extractImyContents(File chaquopyDir, String imyName) {
        File imyFile = new File(chaquopyDir, imyName);
        if (!imyFile.exists()) return false;

        String dirName = imyName.replace(".imy", "");
        File extractDir = new File(chaquopyDir, dirName);
        boolean updated = false;

        try (ZipFile zip = new ZipFile(imyFile)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;

                File destFile = new File(extractDir, entry.getName());
                // 长度相同也可能内容已变（同长度源码改动），用 CRC 实测
                if (destFile.exists() && destFile.length() == entry.getSize() && entry.getCrc() == fileCrc(destFile)) continue;

                destFile.getParentFile().mkdirs();
                Io.write(destFile, zip.getInputStream(entry));
                updated = true;
            }
        } catch (Exception e) {
            LOG.e("PySpider", "extractImy " + imyName + ": " + e.getMessage());
        }
        return updated;
    }

    /** 文件 CRC32（与 ZipEntry.getCrc 同算法，内容实测比对用） */
    private static long fileCrc(File file) throws Exception {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        try (java.io.InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) > 0) crc.update(buffer, 0, count);
        }
        return crc.getValue();
    }
}
