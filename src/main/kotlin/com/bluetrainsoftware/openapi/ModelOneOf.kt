package com.bluetrainsoftware.openapi

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.media.Schema
import org.openapitools.codegen.utils.ModelUtils

/**
 * A `oneOf` or `anyOf` whose choices are all models, with a discriminator that says which one of them the JSON is. It becomes
 * a sealed class that each of the models implements.
 *
 * @param choices the name of each schema, and the values of the discriminator that mean it is that one
 */
class ModelOneOf private constructor(
  val nullable: Boolean,
  private val discriminator: String,
  val choices: Map<String, Set<String>>
) {
  fun toTemplate(classname: String, toModelName: (String) -> String): Map<String, Any> {
    val itemType = classname + if (nullable) "?" else ""

    return mapOf(
      "nullable" to nullable,
      "discriminator" to dartString(discriminator),
      "listType" to "List<$itemType>",
      "setType" to "Set<$itemType>",
      "choices" to choices.map { (schemaName, values) ->
        mapOf("classname" to toModelName(schemaName), "values" to values.joinToString(" || ") { dartString(it) })
      }
    )
  }

  private fun dartString(value: String) = ValueOneOf.dartLiteral(value)!!

  companion object {
    /** @return null if it isn't one of these, which includes when we cannot tell the choices apart */
    fun from(openAPI: OpenAPI, name: String, schema: Schema<*>): ModelOneOf? {
      val refs = ValueOneOf.choices(schema) ?: return null
      val property = schema.discriminator?.propertyName ?: return null

      if (!schema.allOf.isNullOrEmpty() || !schema.properties.isNullOrEmpty()) return null

      val nullable = schema.nullable == true || refs.any { ModelUtils.getType(it) == "null" }
      val names = refs.filter { ModelUtils.getType(it) != "null" }
        .map { choice -> choice.`$ref`?.let { ModelUtils.getSimpleRef(it) } ?: return null }
        .distinct()

      if (names.isEmpty() || names.any { !isModel(openAPI, it, name) }) return null

      val mapped = schema.discriminator.mapping.orEmpty().entries
        // it can be a reference or just the name of the schema
        .groupBy({ ModelUtils.getSimpleRef(it.value) ?: it.value }, { it.key })
      val enums = names.associateWith { enumOf(openAPI, openAPI.components.schemas[it], property) }
      // if they all share the one enum, it doesn't tell us which is which
      val enumsAreDistinct = enums.values.flatten().let { it.size == it.toSet().size }

      val choices = names.associateWith { choice ->
        mapped[choice]?.toSet()
          ?: enums.getValue(choice).takeIf { it.isNotEmpty() && enumsAreDistinct }
          ?: setOf(choice) // this is what the OpenAPI spec says it is if there is nothing else
      }

      return ModelOneOf(nullable, property, choices)
    }

    private fun isModel(openAPI: OpenAPI, choice: String, union: String): Boolean {
      val schema = openAPI.components.schemas[choice] ?: return false

      if (!schema.oneOf.isNullOrEmpty() || !schema.anyOf.isNullOrEmpty()) return false
      // it already extends it
      if (schema.allOf?.any { it.`$ref` != null && ModelUtils.getSimpleRef(it.`$ref`) == union } == true) return false

      return !schema.allOf.isNullOrEmpty() || !schema.properties.isNullOrEmpty()
    }

    private fun enumOf(openAPI: OpenAPI, schema: Schema<*>?, property: String, depth: Int = 0): Set<String> {
      val resolved = schema?.let { ModelUtils.getReferencedSchema(openAPI, it) }
      if (resolved == null || depth > 20) return emptySet()

      val found = resolved.properties?.get(property)?.let { ModelUtils.getReferencedSchema(openAPI, it) }
      if (found != null) {
        return (found.enum ?: listOfNotNull(found.const)).filterNotNull().map { it.toString() }.toSet()
      }

      return resolved.allOf.orEmpty().asReversed().map { enumOf(openAPI, it, property, depth + 1) }
        .firstOrNull { it.isNotEmpty() } ?: emptySet()
    }
  }
}
