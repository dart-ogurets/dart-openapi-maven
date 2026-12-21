package com.bluetrainsoftware.openapi

import com.fasterxml.jackson.databind.node.ObjectNode
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.media.ComposedSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.parser.ObjectMapperFactory
import io.swagger.v3.parser.util.OpenAPIDeserializer
import org.openapitools.codegen.*
import org.openapitools.codegen.config.GlobalSettings
import org.openapitools.codegen.languages.DartClientCodegen
import org.openapitools.codegen.model.ModelMap
import org.openapitools.codegen.model.ModelsMap
import org.openapitools.codegen.model.OperationsMap
import org.openapitools.codegen.utils.CamelizeOption
import org.openapitools.codegen.utils.ModelUtils
import org.openapitools.codegen.utils.StringUtils
import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.*
import java.util.function.Consumer
import java.util.regex.Pattern
import java.util.stream.Collectors

class DartV3ApiGenerator : DartClientCodegen() {
  private var filterDeprecatedApis = false
  private var filterDeprecatedModels = false
  private var dynamicOneOf = false
  // the oneOf schemas that only hold values, by the name of the schema
  private val valueOneOfs: MutableMap<String, ValueOneOf> = HashMap()
  // the oneOf and anyOf schemas that are a choice of models, by the name of the schema
  private val modelOneOfs: MutableMap<String, ModelOneOf> = LinkedHashMap()

  companion object {
    private const val LIBRARY_NAME = "dart2-api"
    private const val DART2_TEMPLATE_FOLDER = "dart2-v3template"
    private const val ONE_OF_VALUES = "oneOfValues"

    private val log = LoggerFactory.getLogger(DartV3ApiGenerator::class.java)
  }

  init {
    // we don't need form "inline" models, but the code in the OpenAPI library is incorrect
    // it drops component schema models used by the parameters sent to the API methods
    // so we have to go through and delete them afterwards
    GlobalSettings.setProperty("skipFormModel", "false")
    library = LIBRARY_NAME
    supportedLibraries.clear()
    supportedLibraries[LIBRARY_NAME] = LIBRARY_NAME
  }

  override fun getName(): String {
    return LIBRARY_NAME
  }

  override fun getHelp(): String {
    return "dart2 api generator. generates all classes and interfaces with jax-rs annotations with jersey2 extensions" +
      " as necessary"
  }

  // we keep track of this for the serialiser/deserialiser
  private var extraInternalEnumProperties: MutableList<CodegenProperty> = ArrayList()

  // when external classes are used for the "type" field
  private var extraPropertiesThatUseExternalFormatters: MutableList<CodegenProperty> = ArrayList()

  override fun processOpts() {
    super.processOpts()

    // replace Object with dynamic
    typeMapping["object"] = "dynamic"
    typeMapping["AnyType"] = "dynamic"
    typeMapping["file"] = "ApiResponse"
    typeMapping["binary"] = "ApiResponse"

    // override the location
    templateDir = DART2_TEMPLATE_FOLDER
    embeddedTemplateDir = templateDir
    val libFolder = sourceFolder + File.separator + "lib"
    supportingFiles.clear()

    // none of these are useful.
    apiTestTemplateFiles.clear()
    apiDocTemplateFiles.clear()
    modelTestTemplateFiles.clear()
    modelDocTemplateFiles.clear()
    supportingFiles.add(SupportingFile("pubspec.mustache", "", "pubspec.yaml"))
    supportingFiles.add(SupportingFile("api_client.mustache", libFolder, "api_client.dart"))
    supportingFiles.add(SupportingFile("apilib.mustache", libFolder, "api.dart"))
    additionalProperties["x-internal-enums"] = extraInternalEnumProperties
    additionalProperties["x-external-formatters"] = extraPropertiesThatUseExternalFormatters
    filterDeprecatedApis = additionalProperties["filter-deprecated-apis"] != null
    filterDeprecatedModels = additionalProperties["filter-deprecated-models"] != null
    dynamicOneOf = when (val mode = additionalProperties[ONE_OF_VALUES]?.toString()?.trim() ?: "typed") {
      "typed" -> false
      "dynamic" -> true
      else -> throw IllegalArgumentException("$ONE_OF_VALUES must be `typed` or `dynamic`, not `$mode`")
    }
  }

  /**
   * This is after any inline oneOf definitions have been moved into the components, so this will find those as well.
   */
  override fun preprocessOpenAPI(openAPI: OpenAPI) {
    super.preprocessOpenAPI(openAPI)

    val schemas = openAPI.components?.schemas ?: return

    schemas.forEach { (name, schema) ->
      // if they have told us what to use for it, leave it alone
      if (!isMappedByUser(name)) {
        ValueOneOf.from(openAPI, schema)?.let { valueOneOfs[name] = it }
        ModelOneOf.from(openAPI, name, schema)?.let { oneOf ->
          if (oneOf.choices.keys.none { isMappedByUser(it) }) {
            modelOneOfs[name] = oneOf
          }
        }

        if (ValueOneOf.choices(schema) != null && !valueOneOfs.containsKey(name) && !modelOneOfs.containsKey(name)) {
          log.warn("{} is a oneOf or anyOf that is not all values, nor all models with a discriminator, so it will be " +
            "one class with the fields of all of them", name)
        }
      }
    }

    if (dynamicOneOf) {
      ValueOneOf.removeReferences(openAPI, valueOneOfs.keys)
      valueOneOfs.keys.forEach { schemas.remove(it) }
      valueOneOfs.clear()
    }
  }

  private fun isMappedByUser(schemaName: String) =
    schemaMapping.containsKey(schemaName) || importMapping.containsKey(toModelName(schemaName))

  /**
   * People because they are able to include custom mappings, may need to include 3rd party libraries in their pubspec.
   */
  private fun processPubspecMappings() {
    splitSpecifiedExtraDependenciesIntoList("pubspec-dependencies", "x-dart-deps")
    splitSpecifiedExtraDependenciesIntoList("pubspec-dev-dependencies", "x-dart-devdeps")
  }

  // this allows a user to specify additional dependencies required for this artifact, it spits
  // the comma separated list into a proper list, removing empty ones and makes it available in the appropriate
  // vendor-prefix to allow the mustache template to pick it up
  private fun splitSpecifiedExtraDependenciesIntoList(addnPropertiesTag: String, vendorPrefix: String) {
    val depsKey = additionalProperties[addnPropertiesTag] as String?
    val deps: MutableList<String> = ArrayList()

    additionalProperties[vendorPrefix] = deps

    depsKey?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach { deps.add(it) }
  }

  /**
   * Because Dart is generating a library, some of the files may be included in the Maven project to be local libs and
   * thus need to have a "part" reference. Others will need to be imported.
   */
  private fun processImportMappings() {
    val partImports: MutableList<String> = ArrayList() // if they have included them locally, no "package" names
    val dartImports: MutableList<String> = ArrayList()

    additionalProperties["x-dart-imports"] = dartImports
    additionalProperties["x-dart-parts"] = partImports

    importMapping.forEach { (_: String, value: String) ->
      if (!value.startsWith("package:")) {
        partImports.add(value)
      } else {
        dartImports.add(value)
      }
    }
  }

  // don't just add stuff to the end of the name willy-nilly, check it is a reserved word first
  override fun escapeReservedWord(name: String): String {
    return if (isReservedWord(name)) name + "_" else name
  }

  override fun toVarName(originalName: String): String? {
    var name = originalName

    if (reservedWordsMappings.containsKey(name)) {
      return reservedWordsMappings()[name]
    }

    name = name.replace("-".toRegex(), "_")
      .replace(" ".toRegex(), "_")
      .replace("\\$".toRegex(), "__")
      .replace("\\^".toRegex(), "__")
      .replace("\\+".toRegex(), "_")
      .replace("=".toRegex(), "__").trim { it <= ' ' }

    if (!name.matches("^[A-Z_]*$".toRegex())) {
      name = StringUtils.camelize(name, CamelizeOption.LOWERCASE_FIRST_CHAR)
      if (name.matches("^\\d.*".toRegex())) {
        name = "n$name"
      }
      if (isReservedWord(name)) {
        name = escapeReservedWord(name)
      }
    }
    return name
  }

  override fun toModelFilename(name: String): String {
    return if (name.contains(".")) {
      val lastIndex = name.lastIndexOf(".")
      val path = name.substring(0, lastIndex).replace(".", File.separator).replace('-', '_')
      val modelName = name.substring(lastIndex + 1)
      path + File.separator + StringUtils.underscore(toModelName(modelName))
    } else {
      StringUtils.underscore(toModelName(name))
    }
  }

  // use this one on the INSIDE of a List<X?> - where X is the inside type passed here
  private fun propertyListOrMapSuffix(cp: CodegenProperty): String {
    return if (cp.isNullable && "dynamic" != cp.dataType) "?" else ""
  }

  // use this one on the OUTSIDE of a List<X>? where the outside type is passed here (not X)
  private fun listOrMapSuffix(cp: CodegenProperty): String {
    return if (cp.isNullable && "dynamic" != cp.dataType) "?" else ""
  }

  private fun correctPropertyForBinary(model: CodegenModel, cp: CodegenProperty, classLevelField: Boolean): Boolean {
    if (cp.isArray) {
      return correctPropertyForBinary(model, cp.items, classLevelField)
    }

    if (cp.isFile || cp.isBinary) {
      cp.dataType = "MultipartFile"
      cp.baseType = cp.dataType

      return true
    }

    return false
  }

  // a list or map has the same complexType as what is inside it
  private fun valueOneOfFor(cp: CodegenProperty): ValueOneOf? =
    valueOneOfs.entries.find { toModelName(it.key) == cp.complexType }?.value

  private fun nullable(cp: CodegenProperty): Boolean {
    if (cp.vendorExtensions.containsKey("x-inner")) {
      //  the default for nullable is true, so if it is false we should always honour it
      return cp.isNullable
    }

    return !cp.required || cp.isNullable
  }

  /**
   * this is part of the process of walking all the way down the tree of the properties through all .items
   * and correcting their data for Dart use.
   *
   * model: the model this property tree element is in
   * cp: the property tree element
   * classLevelField: is this actually a field at the top level, sub-fields may not have transforms applied.
   */
  private fun correctInternals(model: CodegenModel, cp: CodegenProperty, classLevelField: Boolean) {
    valueOneOfFor(cp)?.let {
      if (it.hasContainer) {
        cp.vendorExtensions["x-deep-equality"] = true
      }
      if (it.defaultValue != null && !cp.isContainer) {
        cp.defaultValue = "const ${cp.complexType}._(${it.defaultValue})"
      }
    }

    if (cp.name == "other") {
      // clashes with the name of the parameter to operator ==
      cp.vendorExtensions["x-named-other"] = true
    }

    if (nullable(cp)) {
      cp.vendorExtensions["x-dart-nullable"] = "1"
    }

    if ("int" == cp.dataType) {
      cp.isInteger = true // OpenAPI is saying int64 int is not an integer
    }
    if (("DateTime" == cp.complexType) || ("Date" == cp.complexType)) {
      cp.isDateTime = "date-time" == cp.getDataFormat()
      cp.isDate = "date" == cp.getDataFormat()
    }

    if ("dynamic" == cp.complexType) {
      cp.isAnyType = true
      cp.isPrimitiveType = true
    }

    if ("dynamic" == cp.dataType) {
      cp.vendorExtensions["x-simpledynamic"] = "t"
    }

    // if the var is binary, fix it to be a MultipartFile
    if (correctPropertyForBinary(model, cp, classLevelField)) {
      cp.vendorExtensions["x-var-is-binary"] = "true"
    }

    val isComposedEnum = if (cp.isModel) {
      detectHiddenEnum(cp, model)
    } else {
      false
    }

    if (cp.isArray && cp.uniqueItems) { // the mustache model doesn't have access in "items" to the fact these are unique and needs to
      cp.items.vendorExtensions["x-array-items-unique"] = "true"
    }

    if (cp.allowableValues != null && cp.allowableValues["enumVars"] != null || isComposedEnum) {
      // "internal" enums
      if (cp.getMin() == null && cp.complexType == null) {
        cp.enumName = model.classname + cp.nameInPascalCase + "Enum"
        if (cp.isArray) {
          cp.dataType = listSetPrefix(cp) + cp.enumName + propertyListOrMapSuffix(cp.items) + ">"  + listOrMapSuffix(cp)
          if (cp.isNullable && cp.items != null) {
            cp.items.vendorExtensions["x-list-null"] = "true"
          }
        } else if (cp.isMap) {
          cp.dataType = "Map<String, " + cp.enumName + propertyListOrMapSuffix(cp.items) + ">" + listOrMapSuffix(cp)
        } else {
          cp.dataType = cp.enumName + propertyListOrMapSuffix(cp)
          if (cp.defaultValue != null) {
            if (cp.defaultValue.startsWith("'") && cp.defaultValue.endsWith("'")) {
              cp.defaultValue = cp.defaultValue.substring(1, cp.defaultValue.length - 1)
            }
            cp.defaultValue = cp.dataType + "." + cp.defaultValue
          }
        }

        // we need to add this to the serialiser otherwise it will not correctly serialize
        if (extraInternalEnumProperties.stream().noneMatch { p: CodegenProperty -> p.enumName == cp.enumName }) {
          extraInternalEnumProperties.add(cp)
        }
      } else {
        cp.enumName = cp.complexType
        cp.dataType = cp.enumName + if (cp.isNullable) "?" else ""
      }
      cp.datatypeWithEnum = cp.dataType
      cp.isEnum = true
      cp.isPrimitiveType = false
    }

    // rewrite the entire map/list thing
    if (classLevelField && !cp.isEnum) {
      if (cp.isMap && cp.items != null) {
        val inner = nullGenChild(cp.items)
        cp.vendorExtensions["x-innerMapType"] = inner
        cp.dataType = "Map<String, " + inner + ">" + listOrMapSuffix(cp)
      } else if (cp.isArray && cp.items != null) {
        val inner = nullGenChild(cp.items)
        cp.dataType =
          listSetPrefix(cp) + inner + ">" + listOrMapSuffix(cp)
        if (cp.isNullable && cp.items != null) {
          cp.items.vendorExtensions["x-list-null"] = "true"
        }
      } else {
        cp.dataType = cp.dataType + propertyListOrMapSuffix(cp)
      }
      cp.vendorExtensions["x-innerType"] = cp.dataType
    }

    // if we have a weird format which is a String/int/etc with an unknown format
    if (cp.isString && cp.complexType != null) {
//      cp.vendorExtensions.put("x-extendedType", Boolean.TRUE);
      cp.isModel = true
      if (extraPropertiesThatUseExternalFormatters.stream()
          .noneMatch { c: CodegenProperty -> c.complexType == cp.complexType }
      ) {
        extraPropertiesThatUseExternalFormatters.add(cp)
      }
    }

    cp.vendorExtensions["original-default"] = cp.defaultValue

    if (cp.required || (cp.defaultValue == null && !cp.isNullable)) {
      cp.required = true
    }

    cp.vendorExtensions["required-owned"] = (cp.required && !cp.isInherited)
  }

  // detect whether the schema follows the pattern:
  // "{ "nullable" : true, "allOf" : [ { "$ref" : <SomeEnum> } ]}",
  // if yes, treat it like an enum.
  // this is a fix for https://github.com/dart-ogurets/dart-openapi-maven/issues/48
  private fun detectHiddenEnum(
      cp: CodegenProperty,
      model: CodegenModel
  ): Boolean {
    var isComposedEnum = false
    try {
      val schemaNode = ObjectMapperFactory.createJson().readTree(cp.jsonSchema) as ObjectNode
      val parsedSchema = OpenAPIDeserializer().getSchema(schemaNode, "", null)
      if (parsedSchema is ComposedSchema) {
        val allOfArray// cannot be fixed unless upstream changes its signatures to Schema<?>
          = parsedSchema.allOf
        val oneOfArray// cannot be fixed unless upstream changes its signatures to Schema<?>
          = parsedSchema.oneOf
        val anyOfArray// cannot be fixed unless upstream changes its signatures to Schema<?>
          = parsedSchema.anyOf
        if (allOfArray.size == 1 && anyOfArray == null || anyOfArray!!.isEmpty() && oneOfArray == null || oneOfArray!!.isEmpty()) {
          val singleRef = allOfArray[0].`$ref`
          if (singleRef != null) {
            val extractLastPathComponent = Pattern.compile("#/components/schemas/([a-zA-Z\\d.\\-_]+)")
              .matcher(singleRef)
            if (extractLastPathComponent.matches()) {
              openAPI.components.schemas[extractLastPathComponent.group(1)]?.let { schema ->
                val referencedEnum = schema.enum
                if (referencedEnum != null && referencedEnum.isNotEmpty()) {
                  isComposedEnum = true
                  cp.isModel = false
                  cp.isEnum = true
                  cp.isAnyType = false
                }
              }
            }
          }
        }
      }
    } catch (e: Exception) {
      log.error(
        "An Exception was thrown attempting to determine if model {} is an enum wrapped in an allOf composition: {}",
        model.name, e.toString()
      )
      // continue Execution
    }
    return isComposedEnum
  }

  private fun listSetPrefix(cp: CodegenProperty): String {
    return if (cp.uniqueItems) "Set<" else "List<"
  }

  private fun nullGenChild(cp: CodegenProperty): String {
    val value: String = if (cp.isMap) {
      "Map<String, " + nullGenChild(cp.items) + ">" + listOrMapSuffix(cp)
    } else if (cp.isArray) {
      listSetPrefix(cp) + nullGenChild(cp.items) + ">" + listOrMapSuffix(cp)
    } else {
      cp.dataType + propertyListOrMapSuffix(cp)
    }

    cp.vendorExtensions["x-innerType"] = value

    return value
  }

  // this allows us to keep track of files to remove at the end
  // because of a bug in the OpenAPI generator around Form models
  private val modelFilesNotToDeleted: MutableList<String> = ArrayList()

  // for debugging inevitable weirdness in the model generated
  override fun updateAllModels(originalModels: MutableMap<String, ModelsMap>): Map<String, ModelsMap> {
    super.updateAllModels(originalModels)

    val allModels = mutableMapOf<String, CodegenModel>()

    originalModels.values.forEach { modelData: ModelsMap ->
      if (modelData.models != null) {
        determineInterestingModels(modelData.models, allModels)
      }
    }
    // this has to be before we look at any fields, because these don't have any
    tagOneOfs(allModels)
    // we need this one before the rest
    updateModelsWithAllOfInheritance(allModels)
    // this requires knowledge of inheritance
    correctInternalsOfModels(allModels)

    filterNullableArraysByNonInheritedProperties(allModels)

    return originalModels
  }

  private fun tagOneOfs(allModels: Map<String, CodegenModel>) {
    allModels.values.forEach { cm ->
      valueOneOfs[cm.schemaName]?.let {
        cm.vendorExtensions["x-one-of"] = it.toTemplate(cm.classname)
        removeFields(cm)
      }
      modelOneOfs[cm.schemaName]?.let {
        cm.vendorExtensions["x-sealed"] = it.toTemplate(cm.classname, this::toModelName)
        removeFields(cm)
      }

      val implements = modelOneOfs.filterValues { it.choices.containsKey(cm.schemaName) }.keys.map { toModelName(it) }
      if (implements.isNotEmpty()) {
        cm.vendorExtensions["x-implements-sealed"] = implements.joinToString(", ")
      }
      if (implements.isNotEmpty() || cm.parent != null) {
        cm.vendorExtensions["x-overrides"] = true
      }
    }
  }

  // OpenAPI puts all the fields of all the choices into the one class
  private fun removeFields(cm: CodegenModel) {
    cm.vars = mutableListOf()
    cm.hasVars = false
    cm.parent = null
    cm.parentModel = null
  }

  private fun correctInternalsOfModels(allModels: MutableMap<String, CodegenModel>) {
    allModels.values.forEach { cm ->
      cm.vendorExtensions["dartClassName"] = StringUtils.camelize(cm.getClassname())
      if (cm.vars != null) {
        val arraysWithDefaults = mutableListOf<CodegenProperty>()

        cm.vars.forEach { cp: CodegenProperty ->
          var correctingSettings: CodegenProperty? = cp
          var classLevelField = true

          // cycle down from the top, so we know that the top is the top and the
          // rest all the way down aren't, before we start doing any kind of field correction
          while (correctingSettings != null) {
            if (!classLevelField) {
              correctingSettings.vendorExtensions["x-inner"] = "1"
            }
            classLevelField = false

            correctingSettings = correctingSettings.items
          }

          // now we will correct fields
          correctingSettings = cp
          classLevelField = true

          while (correctingSettings != null) {
            correctInternals(cm, correctingSettings, classLevelField)

            classLevelField = false

            correctingSettings = correctingSettings.items
          }

          if ((cp.isArray || cp.isMap) && !cp.required  && !cp.isInherited && cp.defaultValue != null) {
            arraysWithDefaults.add(cp)
          }
        }

        if (arraysWithDefaults.isNotEmpty()) {
          cm.vendorExtensions["x-nullable-arrays-with-defaults"] = arraysWithDefaults
          cm.vendorExtensions["x-has-nullable-arrays-with-defaults"] = "true"
        }
      }
    }
  }

  private fun determineInterestingModels(models: List<ModelMap>, allModels: MutableMap<String, CodegenModel>) {
    models.forEach { modelMap: ModelMap ->
      val cm = modelMap.model ?: return@forEach

      // there is no way to detect these classes other than by name
      if (cm.name.endsWith("_allOf") || cm.vendorExtensions.containsKey("x-skip-generation")) {
        return@forEach // skip this one, it isn't used at all
      }

      // if NOT an inline object we will definitely use it. Only BODY based inline
      // objects will be otherwise used.
      if (!cm.getName().startsWith("inline_object") && cm.classFilename != null) {
        cm.vendorExtensions["isUsedModel"] = "true"
        modelMap["isUsedModel"] = "true"
        modelFilesNotToDeleted.add(cm.classFilename + ".dart")
      }

      if (!cm.name.endsWith("_allOf")) {
        allModels[cm.getName()] = cm
      }
    }
  }

  private fun updateModelsWithAllOfInheritance(models: Map<String, CodegenModel>) {
    // Workaround for https://github.com/OpenAPITools/openapi-generator/issues/11846
    for (cm in models.values) {
      var parent = cm.parentModel

      val properties = cm.vars.map { it.name }.toMutableSet()

      while (parent != null) {
        for (cp in parent.vars) {
          if (!properties.contains(cp.getName())) {
            properties.add(cp.getName())
            cm.vars.add(cp.clone())
            cm.hasVars = true
          }
        }

        parent = parent.parentModel
      }
    }

    for (cm in models.values) {
      if (cm.parent != null) {
        val parent = models[cm.getParent()]
        if (parent == null) {
          log.info("Cannot find parent for class {}:{}", cm.getName(), cm.getParent())
          continue
        }
        val props = parent.vars.associateBy { it.name }

        cm.vars.forEach { property ->
          val matchingName = props[property.getName()]
          if (matchingName != null) {
            property.vendorExtensions["x-dart-inherited"] = true
            property.isInherited = true
          }
        }

        val cmp = Comparator.comparing { cp: CodegenProperty ->
          cp.isInherited
        }

        cm.vars.sortWith(cmp.reversed())
      }
    }
  }

  /**
   * This removes any inherited properties from the nullable arrays
   */
  private fun filterNullableArraysByNonInheritedProperties(models: Map<String, CodegenModel>) {
    for (cm in models.values) {
      val ownVars = cm.vars.filter { v -> !v.isInherited }

      cm.vendorExtensions["x-dart-ownVars"] = ownVars
      cm.vendorExtensions["x-dart-hasOwnVars"] = ownVars.isNotEmpty()

      if (cm.vendorExtensions.containsKey("x-has-nullable-arrays-with-defaults")) {
        val optArrays = (cm.vendorExtensions["x-nullable-arrays-with-defaults"] as List<CodegenProperty>)
          .filter { cp -> ownVars.find { ov -> cp.name ==  ov.name } != null }
          .toList()
        if (optArrays.isEmpty()) { // none left
          cm.vendorExtensions.remove("x-has-nullable-arrays-with-defaults")
          cm.vendorExtensions.remove("x-nullable-arrays-with-defaults")
        } else {
          cm.vendorExtensions["x-nullable-arrays-with-defaults"] = optArrays
        }
      }
    }
  }

  // for debugging inevitable weirdness in the operations generated. DO NOT MODIFY THE MODEL - it has already been
  // generated to the file
  // system
  override fun postProcessOperationsWithModels(operationsMap: OperationsMap, models: MutableList<ModelMap>): OperationsMap? {
    processImportMappings()
    processPubspecMappings()
    val som = super.postProcessOperationsWithModels(operationsMap, models)

    val ops = operationsMap.operations.operation

    if (filterDeprecatedApis) {
      ops.removeIf { it.isDeprecated }
    }

    if (filterDeprecatedModels) {
      models.removeIf { it.model.isDeprecated }
    }

    // at this point, all the model files have actually already been generated to disk, that horse has bolted. What
    // we need to do is figured out which models are "form" based and are not required. Basically anything that is
    // directly used by a form post
    val modelMap: MutableMap<String, CodegenModel> = HashMap()
    val modelMetaMap: MutableMap<String, ModelMap> = HashMap()
    models.forEach(Consumer { m: ModelMap ->
      val cm = m.model
      modelMap[cm.getClassname()] = cm
      modelMetaMap[cm.getClassname()] = m
    })

    for (co in ops) {
      val richOp = co.vendorExtensions["x-dart-rich-operationId"]
      if (richOp != null) {
        co.vendorExtensions["x-dart-extension-name"] = toVarName(richOp.toString())
      }
      val bodyIsFile =
        (co.consumes != null) && (co.consumes.size == 1) && ("application/octet-stream" == co.consumes[0]["mediaType"])

      if (co.bodyParam != null) {
        val cm = modelMap[co.bodyParam.baseType]
        if (cm != null) {
          cm.vendorExtensions["isUsedModel"] = "true"
          modelFilesNotToDeleted.add(cm.classFilename + ".dart")
          modelMetaMap[co.bodyParam.baseType]!!["isUsedModel"] = "true"
        }
      }

      co.formParams.forEach { p ->
        if (!p.required) {
          p.isNullable = true  // because it is by default, it has to be
        }
      }

      co.allParams.forEach(Consumer { p: CodegenParameter ->
        if (p.isFile || p.isBinary || p.isBodyParam && bodyIsFile) {
          if (p.isArray) {
            p.dataType = "List<MultipartFile>"
          } else {
            p.dataType = "MultipartFile"
          }
          p.baseType = p.dataType
        }

        if (p.dataType == "dynamic") {
          p.vendorExtensions["x-simpledynamic"] = "t"
        }
      })
    }
    return som
  }

  override fun toDefaultValue(schema: Schema<*>): String? {
    // default inherited one uses const, and we can't use that anymore as they are inmodifiable
    return if (ModelUtils.isMapSchema(schema)) {
      schema.default?.toString()
    } else if (ModelUtils.isArraySchema(schema)) {
      if (schema.uniqueItems == true) {
        "{}"
      } else {
        schema.default?.toString()
      }
    } else if (ModelUtils.getType(schema) == null && schema.`$ref` == null && schema.default != null) {
      ValueOneOf.dartLiteral(schema.default) // it could be anything, so go by what the default is
    } else if (schema.default != null) {
      val s = if (ModelUtils.isStringSchema(schema)) "'" + schema.default.toString()
        .replace("'", "\\'") + "'" else schema.default.toString()
      if ("null" == s) null else s
    } else {
      null
    }
  }

  override fun addAdditionPropertiesToCodeGenModel(codegenModel: CodegenModel, schema: Schema<*>?) {
    //super.addAdditionPropertiesToCodeGenModel(codegenModel, schema);
    codegenModel.additionalPropertiesType = getSchemaType(ModelUtils.getAdditionalProperties(schema))
    addImport(codegenModel, codegenModel.additionalPropertiesType)
  }

  override fun addOperationToGroup(
    tag: String?, resourcePath: String?, operation: Operation?, co: CodegenOperation,
    operations: Map<String?, List<CodegenOperation?>?>?
  ) {
    super.addOperationToGroup(tag, resourcePath, operation, co, operations)
    tagOperationWithExtension(co.consumes, co.vendorExtensions, "consumes")
    tagOperationWithExtension(co.produces, co.vendorExtensions, "produces")
    val codes = co.responses.stream().map { r: CodegenResponse -> r.code }.collect(Collectors.joining(","))
    co.vendorExtensions["x-valid-status-codes"] = codes
    if (co.returnType == null && co.responses.stream().anyMatch { r: CodegenResponse -> "204" == r.code }) {
      co.vendorExtensions["x-return-no-content"] = java.lang.Boolean.TRUE
    }
  }

  private fun tagOperationWithExtension(
    mediaTypes: List<Map<String, String>>?, extensions: MutableMap<String, Any>,
    midfix: String
  ) {
    val lowerCaseContentTypes = if (mediaTypes != null) mediaTypes.stream().map { p: Map<String, String> ->
      p["mediaType"]!!
        .lowercase(Locale.getDefault())
    }.collect(Collectors.toList()) else ArrayList()
    val prefix = "x-dart-$midfix-"
    if (lowerCaseContentTypes.contains("application/json")) {
      extensions[prefix + "json"] = "application/json"
    } else if (lowerCaseContentTypes.contains("application/x-www-form-urlencoded")) {
      extensions[prefix + "form"] = "application/x-www-form-urlencoded"
    } else if (lowerCaseContentTypes.contains("multipart/form-data")) {
      extensions[prefix + "multipartform"] = "multipart/form-data"
    } else if (lowerCaseContentTypes.contains("application/xml")) {
      extensions[prefix + "xml"] = "application/xml"
    } else if (lowerCaseContentTypes.contains("application/yaml")) {
      extensions[prefix + "yaml"] = "application/yaml"
    } else if (lowerCaseContentTypes.contains("application/octet-stream")) {
      extensions[prefix + "raw"] = "application/octet-stream"
    } else {
      extensions[prefix + "json"] = "application/json" // fallback
    }
  }

  // existing one is unpleasant to use.
  override fun toEnumVarName(value: String, datatype: String?): String? {
    if (value.isEmpty()) {
      return "empty"
    }
    var `var` = value
    if ("number".equals(datatype, ignoreCase = true) ||
      "int".equals(datatype, ignoreCase = true)
    ) {
      `var` = "Number$`var`"
    }
    return toVarName(escapeReservedWord(`var`))
  }

//  Map<String, String> modelNameCache = new HashMap<>();

  //  Map<String, String> modelNameCache = new HashMap<>();
  override fun toModelName(modelName: String): String {
    return if ("dynamic" == modelName) modelName else super.toModelName(modelName)
  }

  override fun postProcess() {
    val flutterDir = if (System.getenv("FLUTTER") == null) System.getenv("DART_BIN") else System.getenv("FLUTTER")

    // we have to do this at the end because we don't know which files to fully delete until
    // after the Operations have been processed, and the post process per file thing happens
    // after each step. We have to do it before the Dart Formatting otherwise it will explode
    // with unreferenced files.
    try {
      val stripLen = "$outputDir/lib/model/".length

      Files.walk(Paths.get("$outputDir/lib/model"))
        .filter { path: Path -> Files.isRegularFile(path) }
        .forEach { p: Path ->
          val modelFilename = p.toFile().absolutePath.substring(stripLen)
          if (!modelFilesNotToDeleted.contains(modelFilename)) {
            p.toFile().delete()
          }
        }
    } catch (ignored: IOException) {
    }

    if (flutterDir != null && isEnablePostProcessFile) {
      val dartPostProcessFile = String.format(
        "%s/bin/cache/dart-sdk/bin/dart format -o write %s", flutterDir,
        outputDir
      )
      try {
//        log.info("auto-fixing generated issues");
//        final Process fix = Runtime.getRuntime().exec(dartPostProcessFixFile);
//        outputStreamToConsole(fix);
//        fix.waitFor();
        log.info("formatting")
        val fmt = Runtime.getRuntime().exec(dartPostProcessFile)
        outputStreamToConsole(fmt)
        fmt.waitFor()
      } catch (e: Exception) {
        log.error("Unable to run dart fix command", e)
      }
    }
  }

  @Throws(Exception::class)
  private fun outputStreamToConsole(proc: Process) {
    var line: String?
    var isr = InputStreamReader(proc.inputStream)
    var rdr = BufferedReader(isr)
    while (rdr.readLine().also { line = it } != null) {
      println(line)
    }
    isr = InputStreamReader(proc.errorStream)
    rdr = BufferedReader(isr)
    while (rdr.readLine().also { line = it } != null) {
      println(line)
    }
  }
}
