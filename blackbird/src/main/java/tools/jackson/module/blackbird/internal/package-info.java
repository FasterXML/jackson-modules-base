/**
 * Blackbird internals: the superclasses of the generated codecs and the
 * module discovery provider. The package is not API and not exported from
 * the module: codecs generated at run time are defined in this module (in
 * the codegen package). A prebaked codec class extends and calls these types
 * from another module: Blackbird, when it is a named module, exports the
 * package to the unnamed module of the loader a codec is looked up through.
 */
package tools.jackson.module.blackbird.internal;
