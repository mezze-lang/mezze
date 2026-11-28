package com.mezze.language.typechecker.compiler

import com.mezze.language.ast.MezzeType
import com.mezze.language.truffleir.PrintType

/**
 * What a native call's answer must look like, for the runtime's contract mode
 * (`CallNativeIR.contract`); null where its type says too little.
 *
 * The call's type as checked, NOT through the module's substitution: a wrapper
 * inlined into a caller brings its own declaration's variables, which the
 * caller's substitution would read as its own (`{ k: 'k }` became `{ k: Int }`).
 * A variable left is a part the contract does not check.
 */
internal fun nativeContractOf(type: MezzeType, printTypeDefs: Map<String, MezzeType>): PrintType? =
    runCatching { PrintTypeBuilder(printTypeDefs).build(type) }.getOrNull()
