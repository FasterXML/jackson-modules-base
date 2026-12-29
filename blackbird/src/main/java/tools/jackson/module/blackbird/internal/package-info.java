/**
 * Blackbird internals: the superclasses of the generated codecs and the
 * module discovery provider. The package is not API and not exported from
 * the module: codecs generated at run time are defined in this module (in
 * the codegen package). A prebaked codec class extends and calls these types
 * from the module of its bean, to which Blackbird exports the package when it
 * looks the codec up.
 */
package tools.jackson.module.blackbird.internal;
