// Modified by 0xkey
package io.zeroxkey.tools

import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.UNIT
import com.squareup.kotlinpoet.asTypeName
import io.zeroxkey.tools.utils.GENERATED_FILE_HEADER
import io.zeroxkey.tools.utils.OperationKind
import io.zeroxkey.tools.utils.SpecCfg
import io.zeroxkey.tools.utils.VersionedActivityTypes
import io.zeroxkey.tools.utils.capitalizeLeading
import io.zeroxkey.tools.utils.classifyOperation
import io.zeroxkey.tools.utils.declaredActivityType
import io.zeroxkey.tools.utils.definitions
import io.zeroxkey.tools.utils.extractLatestVersions
import io.zeroxkey.tools.utils.findProjectRoot
import io.zeroxkey.tools.utils.readJson
import io.zeroxkey.tools.utils.isGeneratedPath
import io.zeroxkey.tools.utils.refineKind
import io.zeroxkey.tools.utils.toScreamingSnake
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.parser.core.models.ParseOptions
import io.swagger.v3.parser.converter.SwaggerConverter
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories

/** Entry point for generating 0xkey HTTP client from OpenAPI specs */
fun main(args: Array<String>) {
    val argv = args.toList()
    fun arg(name: String, default: String? = null): String =
        argv.indexOf(name).takeIf { it >= 0 }?.let { argv.getOrNull(it + 1) } ?: default
        ?: error("Missing $name")

    // Find project root (contains openapi/ directory)
    val projectRoot = findProjectRoot()
    
    // Hardcoded conventions for 0xkey API specs
    val specs = listOf(
        SpecCfg(projectRoot.resolve("openapi/public_api.swagger.json"), prefix = ""),
        SpecCfg(projectRoot.resolve("openapi/auth_proxy.swagger.json"), prefix = "Proxy")
    )
    
    // Configurable parameters
    val outRoot = Path.of(arg("--out"))
    val pkg = arg("--pkg")
    val modelsPkg = arg("--models-pkg")
    val clientClass = arg("--client-class-name", "ZeroXKeyClient")

    specs.forEach { require(Files.exists(it.path)) { "Spec not found: ${it.path}" } }
    outRoot.createDirectories()

    // Parse all specs → OpenAPI 3
    val apis = specs.map { s -> Triple(s, parseToOpenApi3(s.path), readJson(s.path)) }
    generateClientFile(apis, outRoot, pkg, modelsPkg, clientClass)
}

/** Convert Swagger 2.0 to OpenAPI 3 for easier traversal. */
private fun parseToOpenApi3(spec: Path): OpenAPI {
    val opts = ParseOptions().apply { isResolve = true; isFlatten = true }
    return SwaggerConverter().readLocation(spec.toString(), null, opts).openAPI
        ?: error("Failed to parse/convert spec: $spec")
}

fun generateClientFile(
    apis: List<Triple<SpecCfg, OpenAPI, JsonObject>>,
    outRoot: Path,
    pkg: String,
    modelsPkg: String,
    className: String,
) {
    val stamperClass = ClassName("io.zeroxkey.stamper", "Stamper")
    val errorClass = ClassName("io.zeroxkey.http.utils", "ZeroXKeyHttpError")
    val okHttpClient = ClassName("okhttp3", "OkHttpClient")
    val requestCls = ClassName("okhttp3", "Request")
    val toMediaType = MemberName("okhttp3.MediaType.Companion", "toMediaType")
    val toReqBody = MemberName("okhttp3.RequestBody.Companion", "toRequestBody")
    val jsonCls = ClassName("kotlinx.serialization.json", "Json")
    val jsonObject = MemberName("kotlinx.serialization.json", "jsonObject")
    val jsonPrimitive = MemberName("kotlinx.serialization.json", "jsonPrimitive")

    val awaitM = MemberName("", "await")
    val suspendCancellable = MemberName("kotlinx.coroutines", "suspendCancellableCoroutine")
    val withContextM = MemberName("kotlinx.coroutines", "withContext")
    val dispatchersCls = ClassName("kotlinx.coroutines", "Dispatchers")
    val resumeM = MemberName("kotlin.coroutines", "resume")
    val resumeWithExceptionM = MemberName("kotlin.coroutines", "resumeWithException")

    val okCallCls = ClassName("okhttp3", "Call")
    val okCallbackCls = ClassName("okhttp3", "Callback")
    val okResponseCls = ClassName("okhttp3", "Response")
    val ioExceptionCls = ClassName("java.io", "IOException")
    val clientVersionHdr = ClassName("io.zeroxkey.http", "Version")

    val activityResponseCls = ClassName("io.zeroxkey.types", "V1ActivityResponse")
    val activityCls = ClassName("io.zeroxkey.types", "V1Activity")
    val activityStatusCls = ClassName("io.zeroxkey.types", "V1ActivityStatus")
    val activityPollerConfigCls = ClassName("io.zeroxkey.http.utils", "ActivityPollerConfig")
    val transportSecurityCls = ClassName("io.zeroxkey.http", "TransportSecurity")
    val withTransportSecurity = MemberName("io.zeroxkey.http", "withTransportSecurity")

    val stringT = String::class.asTypeName()
    val nullableStringT = stringT.copy(nullable = true)

    val ctor = FunSpec.constructorBuilder()
        .addParameter(
            ParameterSpec.builder("apiBaseUrl", nullableStringT)
                .defaultValue("null")
                .build()
        )
        .addParameter("stamper", stamperClass.copy(nullable = true))
        .addParameter(
            ParameterSpec.builder("http", okHttpClient.copy(nullable = true))
                .defaultValue("null")
                .build()
        )
        .addParameter(
            ParameterSpec.builder("authProxyUrl", nullableStringT)
                .defaultValue("null")
                .build()
        )
        .addParameter(
            ParameterSpec.builder("authProxyConfigId", nullableStringT).defaultValue("null").build()
        )
        .addParameter("organizationId", stringT)
        .addParameter(
            ParameterSpec.builder("activityPoller", activityPollerConfigCls.copy(nullable = true))
                .defaultValue("null")
                .build()
        )
        .addParameter(
            ParameterSpec.builder("transportSecurity", transportSecurityCls)
                .defaultValue("%T.REQUIRE_HTTPS", transportSecurityCls)
                .build()
        )
        .build()

    val typeBuilder = TypeSpec.classBuilder(className)
        .addKdoc("HTTP Client for interacting with 0xkey API (generated). DO NOT EDIT BY HAND.\n")
        .addKdoc("\n")
        .addKdoc("@param transportSecurity which URLs the client may reach. The default only allows https; base\n")
        .addKdoc("URLs are checked when the client is built (throwing [%T.InsecureTransport]) and every\n", ClassName("io.zeroxkey.http.utils", "ZeroXKeyHttpError"))
        .addKdoc("request, including redirects, is checked again before it is sent.\n")
        .primaryConstructor(ctor)
        .addProperty(
            PropertySpec.builder("apiBaseUrl", String::class, KModifier.PRIVATE)
                .initializer(
                    "(%N ?: %S).also { %N.requireAllowed(it, %S) }",
                    "apiBaseUrl", "https://api.0xkey.io", "transportSecurity", "apiBaseUrl",
                )
                .build()
        )
        .addProperty(
            PropertySpec.builder("stamper", stamperClass.copy(nullable = true), KModifier.PRIVATE)
                .initializer("%N", "stamper")
                .build()
        )
        .addProperty(
            PropertySpec.builder("http", okHttpClient, KModifier.PRIVATE)
                .initializer("(%N ?: %T()).%M(%N)", "http", okHttpClient, withTransportSecurity, "transportSecurity")
                .build()
        )
        .addProperty(
            PropertySpec.builder("authProxyUrl", String::class, KModifier.PRIVATE)
                .initializer(
                    "(%N ?: %S).also { %N.requireAllowed(it, %S) }",
                    "authProxyUrl", "https://authproxy.0xkey.io", "transportSecurity", "authProxyUrl",
                )
                .build()
        )
        .addProperty(
            PropertySpec.builder("authProxyConfigId", nullableStringT, KModifier.PRIVATE)
                .initializer("%N", "authProxyConfigId")
                .build()
        )
        .addProperty(
            PropertySpec.builder("organizationId", stringT, KModifier.PRIVATE)
                .initializer("%N", "organizationId")
                .build()
        )
        .addProperty(
            PropertySpec.builder("activityPoller", activityPollerConfigCls, KModifier.PRIVATE)
                .initializer("%N ?: %T()", "activityPoller", activityPollerConfigCls)
                .build()
        )
        .addProperty(
            PropertySpec.builder("json", jsonCls, KModifier.PRIVATE)
                .initializer("%T { ignoreUnknownKeys = true }", jsonCls)
                .build()
        )

    // Add companion object with terminal statuses
    val companionObj = TypeSpec.companionObjectBuilder()
        .addProperty(
            PropertySpec.builder(
                "TERMINAL_ACTIVITY_STATUSES",
                Set::class.asTypeName().parameterizedBy(activityStatusCls)
            )
                .addModifiers(KModifier.PRIVATE)
                .initializer(
                    "setOf(%T.ACTIVITY_STATUS_COMPLETED, %T.ACTIVITY_STATUS_FAILED, %T.ACTIVITY_STATUS_REJECTED, %T.ACTIVITY_STATUS_AUTHENTICATORS_NEEDED)",
                    activityStatusCls, activityStatusCls, activityStatusCls, activityStatusCls
                )
                .build()
        )
        .build()

    typeBuilder.addType(companionObj)

    typeBuilder.addFunction(
        FunSpec.builder("await")
            .addModifiers(KModifier.PRIVATE, KModifier.SUSPEND)
            .receiver(okCallCls)
            .returns(okResponseCls)
            .addCode(
                """
            return %M { cont ->
                this@await.enqueue(object : %T {
                    override fun onFailure(call: %T, e: %T) {
                        if (!cont.isCompleted) cont.%M(e)
                    }
                    override fun onResponse(call: %T, response: %T) {
                        if (!cont.isCompleted) cont.%M(response)
                    }
                })
                cont.invokeOnCancellation { kotlin.runCatching { cancel() }.getOrNull() }
            }
            """.trimIndent(),
                suspendCancellable, okCallbackCls, okCallCls, ioExceptionCls, resumeWithExceptionM,
                okCallCls, okResponseCls, resumeM
            )
            .build()
    )

    // Add pollActivityStatus helper function
    val getActivityBodyCls = ClassName("io.zeroxkey.types", "TGetActivityBody")
    val delayFunc = MemberName("kotlinx.coroutines", "delay")

    typeBuilder.addFunction(
        FunSpec.builder("pollActivityStatus")
            .addModifiers(KModifier.PRIVATE, KModifier.SUSPEND)
            .addParameter("activityId", String::class)
            .addParameter("organizationId", String::class)
            .addParameter("intervalMs", Long::class)
            .addParameter("maxRetries", Int::class)
            .returns(activityCls)
            .addCode(
                """
                var attempts = 0

                while (attempts <= maxRetries) {
                    %M(intervalMs)

                    val pollBody = %T(activityId = activityId, organizationId = organizationId)
                    val pollResponse = getActivity(pollBody)
                    val activity = pollResponse.activity

                    if (activity.status in TERMINAL_ACTIVITY_STATUSES) {
                        return activity
                    }

                    attempts++
                }

                // Return the last polled activity even if max retries exceeded
                val finalPollBody = %T(activityId = activityId, organizationId = organizationId)
                return getActivity(finalPollBody).activity
                """.trimIndent(),
                delayFunc, getActivityBodyCls, getActivityBodyCls
            )
            .build()
    )

    // Generate the reified activity helper function with polling support
    typeBuilder.addFunction(
        FunSpec.builder("activity")
            .addModifiers(KModifier.PRIVATE, KModifier.SUSPEND, KModifier.INLINE)
            .addTypeVariable(
                com.squareup.kotlinpoet.TypeVariableName.invoke("TBodyType").copy(reified = true)
            )
            .addParameter("url", String::class)
            .addParameter("body", com.squareup.kotlinpoet.TypeVariableName.invoke("TBodyType"))
            .addParameter("activityType", String::class)
            .addParameter(ParameterSpec.builder("poll", Boolean::class).defaultValue("true").build())
            .returns(activityCls)
            .addCode(
                """
                if (stamper == null) throw %T.StamperNotInitialized()

                val inputJson = json.encodeToJsonElement(kotlinx.serialization.serializer<TBodyType>(), body)
                val obj = inputJson.%M
                val inputOrgId = obj["organizationId"]
                val inputTimestamp = obj["timestampMs"]

                val params = kotlinx.serialization.json.buildJsonObject {
                    obj.forEach { (k, v) ->
                        if (k != "organizationId" && k != "timestampMs") put(k, v)
                    }
                }
                val ts = inputTimestamp?.%M?.content ?: System.currentTimeMillis().toString()

                // Use provided organizationId from body, or fall back to client's organizationId
                val finalOrgId = inputOrgId ?: kotlinx.serialization.json.JsonPrimitive(organizationId)

                val bodyObj = kotlinx.serialization.json.buildJsonObject {
                    put("parameters", params)
                    finalOrgId.let { put("organizationId", it) }
                    put("timestampMs", kotlinx.serialization.json.JsonPrimitive(ts))
                    put("type", kotlinx.serialization.json.JsonPrimitive(activityType))
                }
                val bodyJson = json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), bodyObj)
                val (hName, hValue) = stamper.stamp(bodyJson)

                val req = %T.Builder()
                    .url(url)
                    .post(bodyJson.%M("application/json".%M()))
                    .header(hName, hValue)
                    .header("X-Client-Version", %T.VERSION)
                    .build()

                val resp = http.newCall(req).%M()

                val initialActivity = resp.use {
                    if (!it.isSuccessful) {
                        val errBody = %M(%T.IO) {
                            kotlin.runCatching { it.body.string() }.getOrNull()
                        }
                        throw %T.RequestFailed(url, it.code, errBody)
                    }
                    val text = %M(%T.IO) { it.body.string() }
                    json.decodeFromString<%T>(text).activity
                }

                // Check if polling is enabled and needed
                if (poll && initialActivity.status !in TERMINAL_ACTIVITY_STATUSES) {
                    return pollActivityStatus(initialActivity.id, initialActivity.organizationId, activityPoller.intervalMs, activityPoller.numRetries)
                }

                return initialActivity
                """.trimIndent(),
                errorClass, jsonObject, jsonPrimitive, requestCls, toReqBody, toMediaType, clientVersionHdr,
                awaitM, withContextM, dispatchersCls, errorClass, withContextM, dispatchersCls, activityResponseCls
            )
            .build()
    )

    // For each spec and each operation, generate a method.
    apis.forEach { (cfg, openAPI, swagger) ->
        val opPrefix = cfg.prefix
        val baseVarName = if (opPrefix.isBlank()) "apiBaseUrl" else "authProxyUrl"
        val isProxy = !opPrefix.isBlank()
        val defs = swagger.definitions()
        val latestVersions = extractLatestVersions(defs)

        openAPI.paths.orEmpty().forEach { (path, item) ->
            if (!isGeneratedPath(opPrefix, path)) return@forEach
            listOfNotNull("post" to item.post).forEach { (method, op) ->
                if (op == null) return@forEach
                val rawId = op.operationId?.takeIf { it.isNotBlank() } ?: return@forEach
                val opId = rawId.substringAfter("_")
                val methodName =
                    if (isProxy) opPrefix.lowercase() + opId else opId.replaceFirstChar { it.lowercaseChar() }

                // Resolve request & response schema refs
                val reqSchemaRef = if (method == "post")
                    op.requestBody?.content?.get("application/json")?.schema?.`$ref` else null
                val respSchemaRef = op.responses["200"]
                    ?.content?.get("application/json")
                    ?.schema?.`$ref`

                // Activity type declared by the request schema's `type` enum (e.g. ACTIVITY_TYPE_SOL_SEND_TRANSACTION_V2).
                // TypesGenerator builds the intent body from the same schema, so the posted type must follow it unless
                // VersionedActivityTypes pins a version. The ref is OAS3-shaped ("#/components/schemas/<name>").
                val declaredActivityType: String? = declaredActivityType(reqSchemaRef?.let { defs[it.substringAfterLast('/')] })
                val activityTypeFallback = "ACTIVITY_TYPE_" + opId.toScreamingSnake()
                val activityTypeKey = VersionedActivityTypes.keyFor(declaredActivityType ?: activityTypeFallback)

                // Body DTO type (if present)
                val bodyDto: ClassName? = reqSchemaRef?.let { ref ->
                    val schemaName = opId.substringAfter("_")
                    val typeName = (opPrefix.ifBlank { "" }) + "T" + schemaName + "Body"
                    ClassName(modelsPkg, typeName)
                }

                // Response type (or Unit)
                val respType: TypeName = respSchemaRef?.let { ref ->
                    val schemaName = opId.substringAfter("_")
                    val typeName = (opPrefix.ifBlank { "" }) + "T" + schemaName + "Response"
                    ClassName(modelsPkg, typeName)
                } ?: UNIT

                // Generate normal request
                val funSpec = FunSpec.builder(methodName)
                    .addModifiers(KModifier.SUSPEND)
                    .returns(respType)
                    .apply {
                        // URL from correct base
                        addStatement("val url = %L", "\"$$baseVarName$path\"")
                        val kind = refineKind(classifyOperation(methodName, path), reqSchemaRef?.let { defs[it.substringAfterLast('/')] })

                        if (kind == OperationKind.Query) {
                            // ----- POST WITH JSON BODY -----
                            addParameter("input", bodyDto!!)
                            if (isProxy) addStatement(
                                "if (authProxyConfigId.isNullOrBlank()) throw %T.MissingAuthProxyConfigId()",
                                errorClass
                            ) else addStatement(
                                "if (stamper == null) throw %T.StamperNotInitialized()", errorClass
                            )
                            
                            // Add organizationId fallback logic for queries
                            if (!isProxy) {
                                addStatement(
                                    "val bodyJson = json.encodeToJsonElement(%T.serializer(), input).%M.let { obj -> kotlinx.serialization.json.buildJsonObject { obj.filterKeys { it != %S }.forEach { (k, v) -> put(k, v) }; put(%S, obj[%S] ?: kotlinx.serialization.json.JsonPrimitive(organizationId)) } }.let { json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), it) }",
                                    bodyDto, jsonObject, "organizationId", "organizationId", "organizationId"
                                )
                            } else {
                                addStatement(
                                    "val bodyJson = json.encodeToString(%T.serializer(), input)",
                                    bodyDto
                                )
                            }

                            if (isProxy) {
                                addStatement(
                                    "val req = %T.Builder().url(url).post(bodyJson.%M(%S.%M())).header(%S, %N).header(%S, %T.VERSION).build()",
                                    requestCls, toReqBody, "application/json", toMediaType,
                                    "X-Auth-Proxy-Config-ID", "authProxyConfigId",
                                    "X-Client-Version", clientVersionHdr
                                )
                            } else {
                                addStatement("val (hName, hValue) = stamper.stamp(bodyJson)")
                                addStatement(
                                    "val req = %T.Builder().url(url).post(bodyJson.%M(%S.%M())).header(hName, hValue).header(%S, %T.VERSION).build()",
                                    requestCls, toReqBody, "application/json", toMediaType,
                                    "X-Client-Version", clientVersionHdr
                                )
                            }
                        } else if (kind == OperationKind.Activity || kind == OperationKind.ActivityDecision) {
                            // ----- POST WITH JSON BODY -----
                            addParameter("input", bodyDto!!)

                            if (isProxy) {
                                addStatement(
                                    "if (authProxyConfigId.isNullOrBlank()) throw %T.MissingAuthProxyConfigId()",
                                    errorClass
                                )
                                // proxy unchanged
                                addStatement(
                                    "val bodyJson = json.encodeToString(%T.serializer(), input)",
                                    bodyDto
                                )
                                addStatement(
                                    "val req = %T.Builder().url(url).post(bodyJson.%M(%S.%M())).header(%S, %N).header(%S, %T.VERSION).build()",
                                    requestCls, toReqBody, "application/json", toMediaType,
                                    "X-Auth-Proxy-Config-ID", "authProxyConfigId",
                                    "X-Client-Version", clientVersionHdr
                                )
                            } else {
                                // ------ PUBLIC: use activity helper ------
                                val activityResultType = respSchemaRef?.let { ref ->
                                    val schemaName = opId.substringAfter("_")

                                    val versioned =
                                        VersionedActivityTypes.map[activityTypeKey]

                                    // search for intents matching the above version
                                    val candidate = versioned?.let { v ->
                                        defs.keys.firstOrNull { k ->
                                            k == v.third
                                        }
                                    }

                                    val resultName =
                                        candidate
                                            ?.removePrefix("v1")
                                            ?.replaceFirstChar { it.lowercase() }
                                            ?: latestVersions["${schemaName}Result"]?.formattedKeyName
                                    resultName?.let { "${opPrefix.ifBlank { "" }}$it" }
                                }
                                val versioned = VersionedActivityTypes.resolve(declaredActivityType, activityTypeFallback)
                                addStatement("val activityType = %S", versioned)
                                // A vote is answered with the activity it was cast on. That one may wait for
                                // other approvers, so it is returned as it is, like in sdk-js and sdk-swift.
                                val poll = if (kind == OperationKind.ActivityDecision) ", poll = false" else ""
                                addStatement("val activityRes = activity<%T>(url, input, activityType$poll)", bodyDto)

                                if (kind == OperationKind.Activity && activityResultType != null) addStatement("return %T(activity = activityRes, result = activityRes.result?.$activityResultType ?: throw %T.ActivityNotCompleted(activityRes, %S))", respType, errorClass, path)
                                else addStatement("return %T(activity = activityRes)", respType)
                            }
                        } else {
                            // ----- POST WITH NO BODY (noop / anchor / ping) -----
                            addStatement(
                                "if (stamper == null) throw %T.StamperNotInitialized()",
                                errorClass
                            )
                            addStatement("val bodyJson = %S", "{}")

                            if (isProxy) {
                                addStatement(
                                    "val req = %T.Builder().url(url).post(bodyJson.%M(%S.%M())).header(%S, %N).header(%S, %T.VERSION).build()",
                                    requestCls, toReqBody, "application/json", toMediaType,
                                    "X-Auth-Proxy-Config-ID", "authProxyConfigId",
                                    "X-Client-Version", clientVersionHdr
                                )
                            } else {
                                addStatement("val (hName, hValue) = stamper.stamp(bodyJson)")
                                addStatement(
                                    "val req = %T.Builder().url(url).post(bodyJson.%M(%S.%M())).header(hName, hValue).header(%S, %T.VERSION).build()",
                                    requestCls, toReqBody, "application/json", toMediaType,
                                    "X-Client-Version", clientVersionHdr
                                )
                            }
                        }

                        if (isProxy || kind != OperationKind.Activity && kind != OperationKind.ActivityDecision) {
                            addStatement("val call = http.newCall(req)")
                            addStatement("val resp = call.%M()", awaitM)
                            beginControlFlow("resp.use {")
                            beginControlFlow("if (!it.isSuccessful)")
                            addStatement(
                                "val errBody = %M(%T.IO) { kotlin.runCatching { it.body.string() }.getOrNull() }",
                                withContextM, dispatchersCls
                            )
                            addStatement(
                                "throw %T.RequestFailed(%S, it.code, errBody)",
                                errorClass, path
                            )
                            endControlFlow()
                            addStatement(
                                "val text = %M(%T.IO) { it.body.string() }",
                                withContextM, dispatchersCls
                            )
                            if (respType == UNIT) {
                                addStatement("return Unit")
                            } else {
                                addStatement(
                                    "return json.decodeFromString(%T.serializer(), text)",
                                    respType
                                )
                            }
                            endControlFlow()
                        }
                    }
                    .build()
                typeBuilder.addFunction(funSpec)

                if (!isProxy) {
                    val tStampCls = ClassName(modelsPkg, "TStamp")
                    val tSignedReqCls = ClassName(modelsPkg, "TSignedRequest")
                    val stampFunName = "stamp" + methodName.capitalizeLeading()

                    val stampFunSpec = FunSpec.builder(stampFunName)
                        .addModifiers(KModifier.SUSPEND)
                        .returns(tSignedReqCls)
                        .apply {
                            addStatement(
                                "if (stamper == null) throw %T.StamperNotInitialized()",
                                errorClass
                            )
                            // Build URL from the correct base (public or proxy base, but we only expose stamp for public)
                            addStatement("val url = %L", "\"$$baseVarName$path\"")
                            val kind = refineKind(classifyOperation(methodName, path), reqSchemaRef?.let { defs[it.substringAfterLast('/')] })

                            if (kind == OperationKind.Query) {
                                if (bodyDto != null) {
                                    // POST with JSON body
                                    addParameter("input", bodyDto)
                                    // Add organizationId fallback for stamp queries
                                    addStatement(
                                        "val bodyJson = json.encodeToJsonElement(%T.serializer(), input).%M.let { obj -> kotlinx.serialization.json.buildJsonObject { obj.filterKeys { it != %S }.forEach { (k, v) -> put(k, v) }; put(%S, obj[%S] ?: kotlinx.serialization.json.JsonPrimitive(organizationId)) } }.let { json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), it) }",
                                        bodyDto, jsonObject, "organizationId", "organizationId", "organizationId"
                                    )
                                } else {
                                    // POST with no body (noop)
                                    addStatement("val bodyJson = %S", "{}")
                                }
                                addStatement("val (hName, hValue) = stamper.stamp(bodyJson)")
                            } else if (kind == OperationKind.Activity || kind == OperationKind.ActivityDecision) {
                                addParameter("input", bodyDto!!)
                                // ------ PUBLIC: build activity envelope ------
                                addStatement(
                                    "val inputElem = json.encodeToJsonElement(%T.serializer(), input)",
                                    bodyDto
                                )
                                addStatement("val obj = inputElem.%M", jsonObject)

                                // extract organizationId and timestampMs if present
                                addStatement("val inputOrgId = obj[%S]", "organizationId")
                                addStatement("val inputTimestamp = obj[%S]", "timestampMs")

                                // parameters = all fields except organizationId/timestampMs
                                addStatement(
                                    "val params = kotlinx.serialization.json.buildJsonObject { obj.forEach { (k, v) -> if (k != %S && k != %S) put(k, v) } }",
                                    "organizationId",
                                    "timestampMs"
                                )

                                // timestamp fallback to now
                                addStatement(
                                    "val ts = inputTimestamp?.%M?.content ?: System.currentTimeMillis().toString()",
                                    jsonPrimitive
                                )

                                // Resolve to the pinned activity type, else the one declared by the request schema, else the op-id-derived name
                                val versioned = VersionedActivityTypes.resolve(declaredActivityType, activityTypeFallback)
                                addStatement("val activityType = %S", versioned)

                                // compose final body
                                addStatement(
                                    "val bodyObj = kotlinx.serialization.json.buildJsonObject { " +
                                            "put(%S, params); " +                                        // parameters
                                            "inputOrgId?.let { put(%S, it) }; " +                          // organizationId (optional)
                                            "put(%S, kotlinx.serialization.json.JsonPrimitive(ts)); " +    // timestampMs
                                            "put(%S, kotlinx.serialization.json.JsonPrimitive(activityType)) " + // type
                                            "}",
                                    "parameters", "organizationId", "timestampMs", "type"
                                )
                                addStatement("val bodyJson = json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), bodyObj)")
                                addStatement("val (hName, hValue) = stamper.stamp(bodyJson)")
                            } else if (kind == OperationKind.Noop) {
                                addStatement("val bodyJson = %S", "")
                                addStatement("val (hName, hValue) = stamper.stamp(bodyJson)")
                            }

                            addStatement(
                                "val stamp = %T(stampHeaderName = hName, stampHeaderValue = hValue)",
                                tStampCls
                            )
                            addStatement(
                                "return %T(body = bodyJson, stamp = stamp, url = url)",
                                tSignedReqCls
                            )
                        }
                        .build()

                    typeBuilder.addFunction(stampFunSpec)
                }
            }
        }
    }

    FileSpec.builder(pkg, className)
        .addFileComment(GENERATED_FILE_HEADER)
        .addAnnotation(
            AnnotationSpec.builder(Suppress::class)
                .useSiteTarget(AnnotationSpec.UseSiteTarget.FILE) // -> @file:Suppress(...)
                .addMember("%S", "unused")
                .addMember("%S", "UNUSED_PARAMETER")
                .addMember("%S", "UNUSED_VARIABLE")
                .addMember("%S", "RedundantVisibilityModifier")
                .addMember("%S", "MemberVisibilityCanBePrivate")
                .addMember("%S", "RedundantSuspendModifier")
                .build()
        )
        .addType(typeBuilder.build())
        .build()
        .writeTo(outRoot)

    println("✅ Generated $pkg.$className (combined)")
}