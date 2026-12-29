package com.adapty.internal.data.cache

internal fun cachedVariationsOutrank(
    cachedAudience: VariationsAudience?,
    cachedSnapshotAt: Long,
    newAudience: VariationsAudience?,
    newSnapshotAt: Long,
    currentAudience: VariationsAudience?,
): Boolean =
    if (newAudience == cachedAudience)
        newSnapshotAt < cachedSnapshotAt
    else
        cachedAudience != null && cachedAudience == currentAudience
