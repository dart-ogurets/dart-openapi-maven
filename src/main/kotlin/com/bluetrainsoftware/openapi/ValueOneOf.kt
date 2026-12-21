package com.bluetrainsoftware.openapi

import com.fasterxml.jackson.databind.node.ValueNode
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.responses.ApiResponse
import org.openapitools.codegen.utils.ModelUtils
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A `oneOf` (or `anyOf`) whose choices are all plain JSON values - booleans, numbers, strings, or lists and maps of values, i.e. none
 * of them is a generated model. These can be told apart just by looking at the JSON, so we can generate a proper type.
 */
class ValueOneOf private constructor(
  val nullable: Boolean,
  /** the default as Dart code, if it has one */
  val defaultValue: String?,
  private val boolean: Boolean,
  private val number: Boolean,
  private val string: Boolean,
  private val listOf: String?,
  private val mapOf: String?
) {
  /** lists and maps in Dart are only equal if they are the same instance, so they need special treatment */
  val hasContainer = listOf != null || mapOf != null

  fun toTemplate(classname: String): Map<String, Any> {
    val kinds = listOfNotNull(
      if (boolean) Kind("asBoolean", "bool", "bool", "", "a boolean") else null,
      if (number) Kind("asNumber", "num", "num", "", "a number") else null,
      if (string) Kind("asString", "String", "String", "", "a string") else null,
      listOf?.let { Kind("asList", "List<$it>", "List", cast(it), "a list") },
      mapOf?.let { Kind("asMap", "Map<String, $it>", "Map", ".cast<String, $it>()", "a map") },
    )
    val itemType = classname + if (nullable) "?" else ""

    return mapOf(
      "nullable" to nullable,
      "allowedTypes" to kinds.joinToString(", ") { it.description },
      "typeCheck" to kinds.joinToString(" || ") { "value is ${it.match}" },
      "listType" to "List<$itemType>",
      "setType" to "Set<$itemType>",
      "accessors" to kinds.map { mapOf("name" to it.name, "type" to it.type, "match" to it.match, "convert" to it.convert) }
    )
  }

  private fun cast(type: String) = if (type == "dynamic") "" else ".cast<$type>()"

  private class Kind(val name: String, val type: String, val match: String, val convert: String, val description: String)

  companion object {
    /** @return null if this isn't a oneOf, or if any of the choices needs a model */
    fun from(openAPI: OpenAPI, schema: Schema<*>): ValueOneOf? {
      val choices = choices(schema) ?: return null

      if (!schema.allOf.isNullOrEmpty() || !schema.properties.isNullOrEmpty() || schema.discriminator != null) {
        return null
      }

      var nullable = isNullable(schema)
      var boolean = false
      var number = false
      var string = false
      var listOf: String? = null
      var mapOf: String? = null

      choices.forEach { choice ->
        val resolved = ModelUtils.getReferencedSchema(openAPI, choice) ?: return null

        if (isComposed(resolved) || !resolved.properties.isNullOrEmpty()) return null

        nullable = nullable || isNullable(resolved)

        when (ModelUtils.getType(resolved)) {
          "boolean" -> boolean = true
          "number", "integer" -> number = true
          "string" -> string = true
          "array" -> listOf = merge(listOf, itemType(openAPI, resolved.items))
          "object" -> mapOf = merge(mapOf, itemType(openAPI, resolved.additionalProperties as? Schema<*>))
          "null" -> nullable = true
          else -> return null
        }
      }

      if (!boolean && !number && !string && listOf == null && mapOf == null) return null

      return ValueOneOf(nullable, dartLiteral(schema.default), boolean, number, string, listOf, mapOf)
    }

    /** @return what is in the oneOf or anyOf, null if there isn't one (or there are both) */
    fun choices(schema: Schema<*>): List<Schema<*>>? {
      if (!schema.oneOf.isNullOrEmpty() && !schema.anyOf.isNullOrEmpty()) return null

      return (schema.oneOf.orEmpty() + schema.anyOf.orEmpty()).takeIf { it.isNotEmpty() }
    }

    /** @return the Dart code for this value, or null if it isn't a simple one */
    fun dartLiteral(value: Any?): String? = when (value) {
      is ValueNode -> if (value.isTextual) dartLiteral(value.textValue()) else if (value.isNull) null else value.asText()
      is Boolean, is Number -> value.toString()
      is String -> "'" + value.replace("\\", "\\\\").replace("'", "\\'").replace("$", "\\$").replace("\n", "\\n") + "'"
      else -> null
    }

    private fun isNullable(schema: Schema<*>) = schema.nullable == true || schema.types?.contains("null") == true

    private fun isComposed(schema: Schema<*>) =
      !schema.oneOf.isNullOrEmpty() || !schema.anyOf.isNullOrEmpty() || !schema.allOf.isNullOrEmpty()

    // two different kinds of list (or map) in the one oneOf have to share an accessor
    private fun merge(existing: String?, type: String) = if (existing == null || existing == type) type else "dynamic"

    private fun itemType(openAPI: OpenAPI, items: Schema<*>?): String {
      val schema = items?.let { ModelUtils.getReferencedSchema(openAPI, it) } ?: return "dynamic"

      if (isComposed(schema)) return "dynamic"

      val type = when (ModelUtils.getType(schema)) {
        "boolean" -> "bool"
        "number", "integer" -> "num"
        "string" -> "String"
        else -> return "dynamic"
      }

      return if (isNullable(schema)) "$type?" else type
    }

    /** Turns every reference to one of these schemas into a reference to nothing in particular, which is an "any type" */
    fun removeReferences(openAPI: OpenAPI, names: Set<String>) {
      val defaults = names.associateWith { openAPI.components.schemas[it]?.default }
      val seen = Collections.newSetFromMap(IdentityHashMap<Schema<*>, Boolean>())

      fun visit(schema: Schema<*>?) {
        if (schema == null || !seen.add(schema)) return

        if (schema.`$ref` != null) {
          val name = ModelUtils.getSimpleRef(schema.`$ref`)
          if (names.contains(name)) {
            schema.`$ref` = null
            defaults[name]?.let { schema.setDefault(it) }
          }
          return
        }

        schema.properties?.replaceAll { _, property -> unwrap(property, names) }
        schema.items = schema.items?.let { unwrap(it, names) }
        (schema.additionalProperties as? Schema<*>)?.let { schema.additionalProperties = unwrap(it, names) }

        schema.properties?.values?.forEach { visit(it) }
        visit(schema.items)
        visit(schema.additionalProperties as? Schema<*>)
        schema.allOf?.forEach { visit(it) }
        schema.oneOf?.forEach { visit(it) }
        schema.anyOf?.forEach { visit(it) }
      }

      fun visit(content: Content?) = content?.values?.forEach { visit(it.schema) }
      fun visit(parameter: Parameter) { visit(parameter.schema); visit(parameter.content) }
      fun visit(response: ApiResponse) { visit(response.content); response.headers?.values?.forEach { visit(it.schema) } }

      openAPI.components?.apply {
        schemas?.values?.forEach { visit(it) }
        parameters?.values?.forEach { visit(it) }
        requestBodies?.values?.forEach { visit(it.content) }
        responses?.values?.forEach { visit(it) }
        headers?.values?.forEach { visit(it.schema) }
      }

      openAPI.paths?.values?.forEach { path ->
        path.parameters?.forEach { visit(it) }
        path.readOperations().forEach { operation ->
          operation.parameters?.forEach { visit(it) }
          visit(operation.requestBody?.content)
          operation.responses?.values?.forEach { visit(it) }
        }
      }
    }

    // an allOf with only the reference in it is how you have to add a description or nullable to a reference
    private fun unwrap(schema: Schema<*>, names: Set<String>): Schema<*> {
      val ref = schema.allOf?.singleOrNull()?.`$ref` ?: return schema

      return if (names.contains(ModelUtils.getSimpleRef(ref))) {
        Schema<Any>().description(schema.description).nullable(schema.nullable)
      } else {
        schema
      }
    }
  }
}
