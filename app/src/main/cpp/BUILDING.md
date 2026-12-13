# libzipstreamlzma.so build recipe

The shipped `app/src/main/jniLibs/arm64-v8a/libzipstreamlzma.so` is built from
`native-lzma.c` plus a static liblzma (xz 5.6.3) with Termux clang
(aarch64-linux-android target):

```sh
# 1. xz 5.6.3 (https://github.com/tukaani-project/xz/releases/tag/v5.6.3)
cmake -S xz-5.6.3 -B xzbuild/android \
  -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64 \
  -DCMAKE_C_COMPILER=$PREFIX/bin/clang \
  -DCMAKE_CXX_COMPILER=$PREFIX/bin/clang++ \
  -DBUILD_SHARED_LIBS=OFF -DCMAKE_BUILD_TYPE=Release -DENABLE_NLS=OFF
cmake --build xzbuild/android --target liblzma -j4

# 2. JNI shim (static liblzma linked in; JDK include dir for jni.h)
clang -O2 -fPIC -shared -o libzipstreamlzma.so native-lzma.c \
  -Ixz-5.6.3/src/liblzma/api -Ixzbuild/android \
  -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
  xzbuild/android/liblzma.a
```

Filter IDs passed from Java must match liblzma `lzma/filter.h`
(DELTA=0x03, X86=0x04, POWERPC=0x05, IA64=0x06, ARM=0x07, ARMTHUMB=0x08,
SPARC=0x09, LZMA1=0x4000000000000001, LZMA2=0x21), and the chain must be in
liblzma encoding order (pre-filters first, LZMA1/LZMA2 last).
