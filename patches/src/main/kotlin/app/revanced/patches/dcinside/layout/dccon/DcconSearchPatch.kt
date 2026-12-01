package app.revanced.patches.dcinside.layout.dccon

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import app.morphe.util.ResourceGroup
import app.morphe.util.asSequence
import app.morphe.util.copyResources
import app.morphe.util.setExtensionIsPatchIncluded
import app.revanced.patches.dcinside.misc.extension.addExtensionPatch
import app.revanced.patches.dcinside.shared.Constants.COMPATIBILITY_DC_INSIDE
import app.revanced.util.smaliReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import org.w3c.dom.Document
import org.w3c.dom.Element

private const val EXTENSION_CLASS =
    "Lapp/revanced/extension/dcinside/patches/DcconSearchPatch;"
private const val SEARCH_BUTTON_ID = "morphe_dccon_search_button"
private const val SEARCH_ICON = "morphe_ic_dccon_search"
private const val LOAD_IMAGE_HELPER = "morpheLoadDcconImage"
private const val SELECT_HELPER = "morpheSelectDccon"
private const val QUEUED_HELPER = "morpheQueuedDccon"

private val dcconSearchResourcesPatch = resourcePatch {
    compatibleWith(COMPATIBILITY_DC_INSIDE)

    execute {
        copyResources(
            "dcinside/dccon-search",
            ResourceGroup("drawable", "$SEARCH_ICON.xml"),
        )

        document("res/values/ids.xml").use { document ->
            val exists = document.getElementsByTagName("item")
                .asSequence()
                .any { it.attributes?.getNamedItem("name")?.nodeValue == SEARCH_BUTTON_ID }

            if (!exists) {
                document.documentElement.appendChild(
                    document.createElement("item").apply {
                        setAttribute("type", "id")
                        setAttribute("name", SEARCH_BUTTON_ID)
                    }
                )
            }
        }

        document("res/layout/view_dccon_picker.xml").use { document ->
            document.addSearchButton()
        }
    }
}

/**
 * Puts a search button at the start of the picker's bottom bar, before the pack tabs.
 */
private fun Document.addSearchButton() {
    val elements = getElementsByTagName("*").asSequence().mapNotNull { it as? Element }.toList()
    if (elements.any { it.getAttribute("android:id").endsWith("/$SEARCH_BUTTON_ID") }) return

    val tabs = elements.firstOrNull { it.getAttribute("android:id").endsWith("/dccon_picker_new_tab") }
        ?: throw PatchException("Could not find dccon_picker_new_tab in view_dccon_picker.xml")

    val button = createElement("ImageView").apply {
        setAttribute("android:id", "@id/$SEARCH_BUTTON_ID")
        setAttribute("android:layout_width", "40.0dp")
        setAttribute("android:layout_height", "0.0dp")
        setAttribute("android:padding", "10.0dp")
        setAttribute("android:src", "@drawable/$SEARCH_ICON")
        setAttribute("android:scaleType", "fitCenter")
        setAttribute("android:contentDescription", "디시콘 검색")
        setAttribute("app:layout_constraintTop_toTopOf", "parent")
        setAttribute("app:layout_constraintBottom_toBottomOf", "parent")
        setAttribute("app:layout_constraintStart_toStartOf", "parent")
        setAttribute("app:tint", "?colorAccent")
    }
    tabs.parentNode.insertBefore(button, tabs)

    tabs.removeAttribute("app:layout_constraintStart_toStartOf")
    tabs.setAttribute("app:layout_constraintStart_toEndOf", "@id/$SEARCH_BUTTON_ID")
}

@Suppress("unused")
val dcconSearchPatch = bytecodePatch(
    name = "DCCon search",
    description = "Adds a search button to the DCCon picker. DCCons are found by AI tags " +
        "(text, emotion, situation) synced from the DCCon Tagger Nextcloud folder, and tags can be edited by long-pressing a result. " +
        "Owned packs switched off in 디시콘 설정 are searchable and sendable too.",
) {
    compatibleWith(COMPATIBILITY_DC_INSIDE)
    dependsOn(addExtensionPatch, dcconSearchResourcesPatch)

    execute {
        setExtensionIsPatchIncluded(EXTENSION_CLASS)
        val extension = mutableClassDefBy(EXTENSION_CLASS)

        // region Bridges to the obfuscated DCCon model classes.

        val iconType = DcconIconToStringFingerprint.method.definingClass
        val (iconDetail, iconPackage, iconTitle, iconImage) = DcconIconToStringFingerprint.method
            .toStringFields(listOf("J", "J", "Ljava/lang/String;", "Ljava/lang/String;"))

        val packageType = DcconPackageToStringFingerprint.method.definingClass
        val (packageId, packageTitle, packageImage) = DcconPackageToStringFingerprint.method
            .toStringFields(listOf("J", "Ljava/lang/String;", "Ljava/lang/String;"))

        // The list response handler reads the DCCon lists first and returns the packs last.
        val listHandler = DcconListResponseFingerprint.method
        val responseType = listHandler.parameterTypes[0].toString()
        val responseListGetters = listHandler.instructions
            .mapNotNull { it.getReference<MethodReference>() }
            .filter { it.definingClass == responseType && it.parameterTypes.isEmpty() && it.returnType == "Ljava/util/List;" }
            .distinct()
        if (responseListGetters.size != 2) {
            throw PatchException("Unexpected DCCon list response getters: $responseListGetters")
        }
        val (iconListGetter, packageListGetter) = responseListGetters

        // The extension reads these fields directly, and ART refuses access to private fields from another class.
        listOf(iconDetail, iconPackage, iconTitle, iconImage, packageId, packageTitle, packageImage)
            .forEach { makePublic(it) }
        // newIcon sets the image after construction, and ART refuses writes to final fields from another class.
        makePublic(iconImage, removeFinal = true)

        extension.replaceBody("packageList", 2, callGetter(responseType, packageListGetter))
        extension.replaceBody("iconList", 2, callGetter(responseType, iconListGetter))
        extension.replaceBody("packageId", 3, getWide(packageType, packageId))
        extension.replaceBody("packageTitle", 2, getObject(packageType, packageTitle))
        extension.replaceBody("packageImage", 2, getObject(packageType, packageImage))
        extension.replaceBody("iconDetail", 3, getWide(iconType, iconDetail))
        extension.replaceBody("iconPackage", 3, getWide(iconType, iconPackage))
        extension.replaceBody("iconTitle", 2, getObject(iconType, iconTitle))
        extension.replaceBody("iconImage", 2, getObject(iconType, iconImage))

        // endregion

        // region Image loading: expose the picker's tab icon loader.

        val pickerClass = DcconPickerLoadImageFingerprint.classDef
        val loadImage = DcconPickerLoadImageFingerprint.method
        val callLoadImage = if (AccessFlags.STATIC.isSet(loadImage.accessFlags)) {
            "invoke-static {p1, p2}, ${loadImage.smaliReference}"
        } else {
            "invoke-direct {p0, p1, p2}, ${loadImage.smaliReference}"
        }
        pickerClass.addStaticHelper(
            LOAD_IMAGE_HELPER,
            listOf("Landroid/widget/ImageView;", "Ljava/lang/String;"),
            "V",
            """
                $callLoadImage
                return-void
            """.trimIndent(),
        )
        extension.replaceBody(
            "loadImage",
            3,
            """
                check-cast p0, ${pickerClass.type}
                invoke-static {p0, p1, p2}, ${pickerClass.type}->$LOAD_IMAGE_HELPER(${pickerClass.type}Landroid/widget/ImageView;Ljava/lang/String;)V
                return-void
            """.trimIndent(),
        )

        // endregion

        // region Selecting a DCCon: hand the picker the same pick event (dccon, isLongPress) as a grid tap or long-press.

        val selectMethod = DcconPickerSelectFingerprint.method
        val eventType = selectMethod.parameterTypes[1].toString()
        val eventClass = mutableClassDefBy(eventType)
        val eventConstructor = eventClass.methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes.map { type -> type.toString() } == listOf(iconType, "Z")
        } ?: throw PatchException("Could not find the DCCon pick event constructor in $eventType")
        val eventIcon = eventClass.methods.singleOrNull {
            it.parameterTypes.isEmpty() && it.returnType == iconType
        } ?: throw PatchException("Could not find the DCCon getter in $eventType")
        val eventLongPress = eventClass.methods.singleOrNull {
            it.parameterTypes.isEmpty() && it.returnType == "Z" && !AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Could not find the long-press getter in $eventType")

        pickerClass.addStaticHelper(
            SELECT_HELPER,
            listOf("Ljava/lang/Object;", "Z"),
            "V",
            """
                new-instance v0, $eventType
                check-cast p1, $iconType
                invoke-direct {v0, p1, p2}, ${eventConstructor.smaliReference}
                invoke-static {p0, v0}, ${selectMethod.smaliReference}
                return-void
            """.trimIndent(),
            registers = 4,
        )
        extension.replaceBody(
            "selectIcon",
            3,
            """
                check-cast p0, ${pickerClass.type}
                invoke-static {p0, p1, p2}, ${pickerClass.type}->$SELECT_HELPER(${pickerClass.type}Ljava/lang/Object;Z)V
                return-void
            """.trimIndent(),
        )

        // The DCCon queued by a long-press (the left half of a 더블콘), which the next tap combines with.
        val setQueued = pickerClass.methods.singleOrNull {
            it.name == "setDcconOnDetail" && it.parameterTypes.size == 1 && it.parameterTypes[0].toString() == iconType
        } ?: throw PatchException("Could not find setDcconOnDetail in ${pickerClass.type}")
        val queuedField = setQueued.instructions.firstNotNullOfOrNull { instruction ->
            instruction.takeIf { it.opcode == Opcode.IPUT_OBJECT }?.getReference<FieldReference>()
        } ?: throw PatchException("Could not find the queued DCCon field")
        pickerClass.addStaticHelper(
            QUEUED_HELPER,
            listOf(),
            "Ljava/lang/Object;",
            """
                iget-object v0, p0, ${queuedField.smaliReference}
                return-object v0
            """.trimIndent(),
            registers = 2,
        )
        extension.replaceBody(
            "queuedIcon",
            2,
            """
                check-cast p0, ${pickerClass.type}
                invoke-static {p0}, ${pickerClass.type}->$QUEUED_HELPER(${pickerClass.type})Ljava/lang/Object;
                move-result-object v0
                return-object v0
            """.trimIndent(),
        )
        setQueued.addInstruction(
            0,
            "invoke-static {p0, p1}, $EXTENSION_CLASS->onQueuedChanged(Landroid/view/View;Ljava/lang/Object;)V",
        )

        // endregion

        // region Creating a DCCon object for a switched-off pack: DcConIcon(detail, defaultsMask, title, package).

        val iconConstructor = mutableClassDefBy(iconType).methods.singleOrNull {
            it.name == "<init>" &&
                it.parameterTypes.map { type -> type.toString() } == listOf("J", "I", "Ljava/lang/String;", "J")
        } ?: throw PatchException("Could not find the DCCon icon constructor in $iconType")
        if (!AccessFlags.PUBLIC.isSet(iconConstructor.accessFlags)) {
            iconConstructor.accessFlags = iconConstructor.accessFlags and
                (AccessFlags.PRIVATE.value or AccessFlags.PROTECTED.value).inv() or AccessFlags.PUBLIC.value
        }
        // The constructor's fields must match the toString order the bridges above read.
        val constructorFields = iconConstructor.instructions
            .filter { it.opcode == Opcode.IPUT_WIDE || it.opcode == Opcode.IPUT_OBJECT }
            .mapNotNull { it.getReference<FieldReference>() }
            .filter { it.definingClass == iconType }
            .map { it.name }
        if (constructorFields.take(3) != listOf(iconDetail.name, iconPackage.name, iconTitle.name)) {
            throw PatchException("Unexpected DCCon icon constructor field order: $constructorFields")
        }

        // 7 locals for invoke-direct/range, then the parameters (detail J, package J, title, image).
        // A defaults mask of 0 keeps every argument; the constructor leaves the image empty, so it is set afterwards.
        extension.replaceBody(
            "newIcon",
            13,
            """
                new-instance v0, $iconType
                move-wide v1, p0
                const/4 v3, 0x0
                move-object v4, p4
                move-wide v5, p2
                invoke-direct/range {v0 .. v6}, ${iconConstructor.smaliReference}
                iput-object p5, v0, ${iconImage.smaliReference}
                return-object v0
            """.trimIndent(),
        )

        // endregion

        // region Hooks.

        DcconPickerConstructorFingerprint.method.apply {
            val inflateIndex = instructions.indexOfFirst {
                val reference = it.getReference<MethodReference>()
                reference?.definingClass == "Landroid/view/View;" && reference.name == "inflate"
            }
            if (inflateIndex < 0) throw PatchException("Could not find picker layout inflation")
            val insertIndex = inflateIndex + if (instructions[inflateIndex + 1].opcode == Opcode.MOVE_RESULT_OBJECT) 2 else 1

            addInstruction(
                insertIndex,
                // Range form: the constructor has more than 16 registers, so p0 may not fit a plain invoke.
                "invoke-static/range {p0 .. p0}, $EXTENSION_CLASS->onPickerCreated(Landroid/view/View;)V",
            )
        }

        // The app's DCCon API requests carry the auth and headers OwnedPacks needs to fetch every owned pack.
        ApiInterceptorFingerprint.method.apply {
            val proceedIndex = instructions.indexOfFirst {
                it.opcode == Opcode.INVOKE_INTERFACE && it.getReference<MethodReference>()?.let { reference ->
                    reference.definingClass == "Lokhttp3/Interceptor\$Chain;" && reference.name == "proceed"
                } == true
            }
            if (proceedIndex < 0) throw PatchException("Could not find proceed in the API interceptor")

            // chain.proceed(request): hand the request to the extension first.
            val request = (instructions[proceedIndex] as FiveRegisterInstruction).registerD
            addInstruction(
                proceedIndex,
                "invoke-static {v$request}, $EXTENSION_CLASS->onApiRequest(Lokhttp3/Request;)V",
            )
        }

        // Every owned DCCon list the app receives, from the server or its cache.
        listHandler.addInstruction(
            0,
            "invoke-static {p0}, $EXTENSION_CLASS->onDcconData(Ljava/lang/Object;)V",
        )

        // A long-press can open the tag editor instead of queuing a 더블콘, depending on the setting.
        selectMethod.apply {
            val locals = implementation!!.registerCount - 2
            if (locals < 2) throw PatchException("Not enough registers in ${selectMethod.smaliReference}")
            addInstructionsWithLabels(
                0,
                """
                    invoke-virtual {p1}, ${eventIcon.smaliReference}
                    move-result-object v0
                    invoke-virtual {p1}, ${eventLongPress.smaliReference}
                    move-result v1
                    invoke-static {p0, v0, v1}, $EXTENSION_CLASS->onIconSelected(Landroid/view/View;Ljava/lang/Object;Z)Z
                    move-result v0
                    if-eqz v0, :original
                    return-void
                    :original
                    nop
                """.trimIndent(),
            )
        }

        // endregion
    }
}

private fun BytecodePatchContext.makePublic(reference: FieldReference, removeFinal: Boolean = false) {
    val field = mutableClassDefBy(reference.definingClass).fields.singleOrNull { it.name == reference.name }
        ?: throw PatchException("Could not find field ${reference.smaliReference}")
    val removed = AccessFlags.PRIVATE.value or AccessFlags.PROTECTED.value or
        if (removeFinal) AccessFlags.FINAL.value else 0
    field.accessFlags = field.accessFlags and removed.inv() or AccessFlags.PUBLIC.value
}

private fun getObject(type: String, field: FieldReference) =
    """
        check-cast p0, $type
        iget-object v0, p0, ${field.smaliReference}
        return-object v0
    """.trimIndent()

private fun callGetter(type: String, getter: MethodReference) =
    """
        check-cast p0, $type
        invoke-virtual {p0}, ${getter.smaliReference}
        move-result-object v0
        return-object v0
    """.trimIndent()

private fun getWide(type: String, field: FieldReference) =
    """
        check-cast p0, $type
        iget-wide v0, p0, ${field.smaliReference}
        return-wide v0
    """.trimIndent()

/**
 * Adds a public static method taking this class's instance plus [parameters], so the extension can reach private members.
 */
private fun MutableClass.addStaticHelper(
    name: String,
    parameters: List<String>,
    returnType: String,
    smali: String,
    registers: Int = parameters.size + 1,
) {
    methods.add(
        ImmutableMethod(
            type,
            name,
            (listOf(type) + parameters).map { ImmutableMethodParameter(it, null, null) },
            returnType,
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(registers),
        ).toMutable().apply {
            addInstructions(0, smali)
        }
    )
}

/**
 * Replaces an extension stub method with new code, with room for [registers] registers (including parameters).
 */
private fun MutableClass.replaceBody(name: String, registers: Int, smali: String) {
    val stub = methods.singleOrNull { it.name == name }
        ?: throw PatchException("Could not find $name in $type")
    methods.remove(stub)
    methods.add(
        ImmutableMethod(
            stub.definingClass,
            stub.name,
            stub.parameterTypes.map { ImmutableMethodParameter(it.toString(), null, null) },
            stub.returnType,
            stub.accessFlags,
            null,
            null,
            MutableMethodImplementation(registers),
        ).toMutable().apply {
            addInstructions(0, smali)
        }
    )
}

/**
 * Fields printed by a Kotlin data class toString, in declaration order.
 * The compiled method reads every field before building the string.
 */
private fun Method.toStringFields(expectedTypes: List<String>): List<FieldReference> {
    val fields = implementation!!.instructions
        .filter { it.opcode == Opcode.IGET || it.opcode == Opcode.IGET_WIDE || it.opcode == Opcode.IGET_OBJECT }
        .mapNotNull { it.getReference<FieldReference>() }
        .filter { it.definingClass == definingClass }

    if (fields.size < expectedTypes.size || fields.take(expectedTypes.size).map { it.type } != expectedTypes) {
        throw PatchException("Unexpected field layout in $definingClass: ${fields.map { it.type }}")
    }
    return fields.take(expectedTypes.size)
}
