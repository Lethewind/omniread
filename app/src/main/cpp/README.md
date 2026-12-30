# Native balloon repair (optional)

`kernel/` holds the Route A sources of OmniInk-SpatialCore, copied byte for byte. Treat them as vendored:
change behaviour in `spatialcore_jni.cpp` or `comic/SpatialCore.kt`, not here.

The reader loads this library only after the comic setting is switched on, and falls back to the Kotlin
pipeline whenever it is missing, rejects a balloon or fails.

Known limits of the kernel:

- It ignores a balloon covering more than 22% of the page (less when it touches the border or is dark).
- Run coordinates are 16-bit, so a side over 32767 pixels must never reach it.
- Its three pool threads keep their scratch buffers until the process ends.
- On paper darker than luminance 115 it paints over outlines, so the caller does not use it there.
- An allocation failure on its own worker threads terminates the process. The caller's pixel caps bound this.

Unit tests load a Linux build of the same sources, made with the NDK's clang and the system CMake.

## Source digests

```
ec26463b7e7633664679b6a2bf8d01b6a8ebdce75dae7199a4ac4b8cd59a1c3c  fft_bragg.cpp
fe7c0f820c2346bf009dc8af71198e6bdc5d12de5a4a94d0362beb646768810d  omniink_core.h
f820cecef79986330a74349517c3f49d8cfdd123286a5049dd0ae3203de0bef5  route_a_edt_pm.cpp
```
