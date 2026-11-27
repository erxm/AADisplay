package io.github.nitsuya.aa.display.xposed.hook.aa

import android.content.SharedPreferences
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import io.github.nitsuya.aa.display.xposed.hook.AaHook
import io.github.nitsuya.aa.display.xposed.hook.HookTarget
import io.github.nitsuya.aa.display.xposed.log
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * 去掉 AA 对 **Google 全家桶**的强制安装要求（本分支“去 Google 依赖”的一部分）。
 *
 * AA（gearhead）启动时会经 FRX/Phenotype 那套“软件包状态”接口逐个校验：
 * Google App（`com.google.android.googlequicksearchbox`）、Maps、Google TTS 缺任一个，
 * 就返回非 READY 并把对应功能置灰/弹“需要安装”，Coolwalk 首页也会因此不完整。
 *
 * 这里把这三个包的状态检查结果**强制改成 READY**，让 AA 认为它们都装好了：
 * 1. 用 DexKit 找“软件包状态”方法：`(Context) -> int`，且用到 Phenotype 的
 *    `"Package %s: installed ver=%d minimum required ver=%d"` 文案；
 * 2. 再用 FRX 的 `"isRequired="` 文案找承载类，配合同一个 `(Context) -> int` 匹配器补漏；
 * 3. `hookAfter` 里从被调对象字段反查包名（兼容 Phenotype 的 `pkg:minVersion` 形式），
 *    命中 `bypassPackages` 且结果 != 1 时改写为 1。
 *
 * 任何一步找不到都抛异常，由 [io.github.nitsuya.aa.display.xposed.hook.AndroidAuoHook]
 * 的 per-hook runCatching 隔离，不影响其它 hook。
 */
object AaFrxRequiredAppsHook : AaHook() {
    override val tagName: String = "AAD_AaFrxRequiredAppsHook"

    /** FRX `PackageState.Status.STATUS_READY`。 */
    private const val STATUS_READY = 1

    private const val PHENOTYPE_VERSION_MARKER =
        "Package %s: installed ver=%d minimum required ver=%d"
    private const val FRX_FLAG_MARKER = "isRequired="

    /** 允许“假装已安装”的包。 */
    private val bypassPackages = setOf(
        "com.google.android.googlequicksearchbox",
        "com.google.android.apps.maps",
        "com.google.android.tts",
    )

    private var statusMethods: List<Method> = emptyList()

    /** 日志去重：同一个包只在第一次改写时打一条。 */
    private val loggedPackages = ConcurrentHashMap.newKeySet<String>()

    override fun isSupportProcess(processName: String): Boolean {
        return processProjection == processName || processCar == processName
    }

    override fun loadDexClass(bridge: DexKitBridge, target: HookTarget) {
        val contextStatusMatcher = MethodMatcher().apply {
            returnType = "int"
            paramTypes("android.content.Context")
        }

        val fromPhenotype = runCatching {
            bridge.findMethod {
                matcher {
                    returnType = "int"
                    paramTypes("android.content.Context")
                    usingStrings {
                        add(PHENOTYPE_VERSION_MARKER, StringMatchType.Equals, false)
                    }
                }
            }.mapNotNull { md ->
                runCatching { md.getMethodInstance(target.classLoader) }.getOrNull()
            }
        }.onFailure { e ->
            log(tagName, "DexKit package-status query failed", e)
        }.getOrDefault(emptyList())

        val fromFrxFlags = runCatching {
            bridge.findClass {
                matcher {
                    usingStrings {
                        add(FRX_FLAG_MARKER, StringMatchType.Contains, false)
                    }
                }
            }.flatMap { classData ->
                classData.methods.findMethod(FindMethod().matcher(contextStatusMatcher))
            }.mapNotNull { md ->
                runCatching { md.getMethodInstance(target.classLoader) }.getOrNull()
            }
        }.onFailure { e ->
            log(tagName, "DexKit FRX class query failed", e)
        }.getOrDefault(emptyList())

        statusMethods = (fromPhenotype + fromFrxFlags).distinctBy {
            "${it.declaringClass.name}#${it.name}"
        }
        log(
            tagName,
            "package-status methods=${statusMethods.size} " +
                statusMethods.map { "${it.declaringClass.name}#${it.name}" },
        )
        if (statusMethods.isEmpty()) {
            throw NoSuchMethodException("AaFrxRequiredAppsHook: no FRX package-status method")
        }
    }

    override fun hook(config: SharedPreferences?, target: HookTarget) {
        var hooked = 0
        for (method in statusMethods) {
            runCatching {
                method.hookAfter { param ->
                    val pkg = packageNameOf(param.thisObject) ?: return@hookAfter
                    if (pkg !in bypassPackages) return@hookAfter
                    if (param.result as? Int == STATUS_READY) return@hookAfter
                    param.result = STATUS_READY
                    if (loggedPackages.add(pkg)) {
                        log(tagName, "bypass required-app check: $pkg")
                    }
                }
                hooked++
            }.onFailure { e ->
                log(tagName, "hook ${method.declaringClass.name}#${method.name} failed", e)
            }
        }
        log(tagName, "hooked package-status methods=$hooked/${statusMethods.size}")
    }

    /**
     * 从被调对象的字符串字段反查包名。
     *
     * FRX 的 PackageState 同时存 `packageName` 与 `pkg:minVersion` 两种形态，
     * 所以先整体命中、再按 `:` 截断命中。
     */
    private fun packageNameOf(instance: Any?): String? {
        if (instance == null) return null
        var clazz: Class<*>? = instance.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type != String::class.java) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(instance) as? String
                }.getOrNull() ?: continue
                if (value in bypassPackages) return value
                val prefix = value.substringBefore(':')
                if (prefix in bypassPackages) return prefix
            }
            clazz = clazz.superclass
        }
        return null
    }
}
