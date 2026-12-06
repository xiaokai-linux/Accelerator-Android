# ---- 保留点 ----
# MaterialCardView / TabLayout 等通过 XML 引用，必要时保留构造器
-keep public class com.google.android.material.** { public protected *; }

# Kotlin 协程 / 反射相关
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-dontwarn kotlin.**

# 本工程不需要额外的 keep 规则：
#  - 所有类都由 Android 框架或本工程直接 new，不存在反射实例化
#  - 无第三方网络/JSON/序列化库，无需保留 model 类字段
# 若后续增加了通过反射加载的组件，请在此补充。
