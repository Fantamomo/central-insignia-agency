package com.fantamomo.slack.radar.utils

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job

fun CoroutineScope.newChildScope(name: String? = null): CoroutineScope {
    val parentContext = coroutineContext
    var context = parentContext + Job(parentContext.job)
    if (name != null) context += CoroutineName(name)
    return CoroutineScope(context)
}