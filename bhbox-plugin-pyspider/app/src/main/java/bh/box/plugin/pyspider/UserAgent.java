package bh.box.plugin.pyspider;

import androidx.annotation.Keep;

import com.github.catvod.Runtime;

/**
 * WebView UA 提供者包装（对齐 FM UserAgent）：经宿主 Runtime.userAgent() 注入点取值，
 * @Keep 保证 Python 经 getUserAgent() 反射可达。
 * 注意：不持有 java.util.function.Supplier（API 24+ 类型，SDK 23 verifier 解析构造签名会失败）。
 */
@Keep
public final class UserAgent {

    @Keep
    public String getUserAgent() {
        return Runtime.userAgent();
    }
}
