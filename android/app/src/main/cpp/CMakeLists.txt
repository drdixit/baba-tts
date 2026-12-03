cmake_minimum_required(VERSION 3.22)
project(babanoise C)

add_library(babanoise SHARED
    babanoise_jni.c
    rnnoise/src/celt_lpc.c
    rnnoise/src/denoise.c
    rnnoise/src/kiss_fft.c
    rnnoise/src/nnet.c
    rnnoise/src/nnet_default.c
    rnnoise/src/parse_lpcnet_weights.c
    rnnoise/src/pitch.c
    rnnoise/src/rnn.c
    rnnoise/src/rnnoise_data.c
    rnnoise/src/rnnoise_tables.c)

target_include_directories(babanoise PRIVATE shim rnnoise/include rnnoise/src)
# Always optimised: unoptimised RNNoise is too slow for live audio in debug builds.
target_compile_options(babanoise PRIVATE -O3 -fvisibility=hidden -w)
target_link_libraries(babanoise m)
