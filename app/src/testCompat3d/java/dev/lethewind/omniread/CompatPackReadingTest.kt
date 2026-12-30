package dev.lethewind.omniread

import dev.lethewind.omniread.omnipack.PackReadingTest
import org.robolectric.annotation.Config

/** API 32 has no platform text extraction; a pack still reads, searches and selects. */
@Config(sdk = [32])
class CompatPackReadingTest : PackReadingTest()
