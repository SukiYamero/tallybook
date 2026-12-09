package com.kurobello.tallybook.core.data.sync.simulation

import java.util.IdentityHashMap
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.instance.FactoryInstanceFactory
import org.koin.core.instance.InstanceFactory
import org.koin.core.instance.ScopedInstanceFactory
import org.koin.core.instance.SingleInstanceFactory
import org.koin.core.module.Module

/**
 * A copy of this module whose definitions hold their own instances. The app's modules are top-level
 * values and a Koin singleton or scoped instance lives in its definition, so two apps booted from
 * the same module objects would share every singleton, scope and open dataset: one device. Each
 * simulated process boots from copies instead.
 */
@OptIn(KoinInternalApi::class)
internal fun Module.isolatedCopy(
    copies: IdentityHashMap<Module, Module> = IdentityHashMap()
): Module {
  copies[this]?.let {
    return it
  }
  val copy = Module()
  copies[this] = copy
  // A definition is registered under every type it is bound to, so one factory has many keys.
  val factories = IdentityHashMap<InstanceFactory<*>, InstanceFactory<*>>()
  for ((key, factory) in mappings) {
    copy.mappings[key] = factories.getOrPut(factory) { factory.empty() }
  }
  copy.scopes.addAll(scopes)
  copy.includes(includedModules.map { it.isolatedCopy(copies) })
  eagerInstances.forEach { eager ->
    copy.eagerInstances.add(factories.getValue(eager) as SingleInstanceFactory<*>)
  }
  return copy
}

private fun InstanceFactory<*>.empty(): InstanceFactory<*> =
    when (this) {
      is SingleInstanceFactory<*> -> SingleInstanceFactory(beanDefinition)
      is ScopedInstanceFactory<*> -> ScopedInstanceFactory(beanDefinition, holdInstance)
      is FactoryInstanceFactory<*> -> FactoryInstanceFactory(beanDefinition)
      else -> error("Cannot copy a ${this::class.simpleName}")
    }
