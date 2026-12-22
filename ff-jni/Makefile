JAVA_HOME ?= $(shell dirname $$(dirname $$(readlink -f $$(which javac))))
LIBDIR := src/main/resources/io/vacco/ff
OUT := out

FG_SRC := src/fg/fg_proc.c src/fg/fg_tap.c src/fg/fg_root.c src/fg/fg_extract.c src/fg/fg_tar.c src/fg/fg_remove.c

all: $(OUT)/fg_jni.so $(OUT)/fg_vmm $(OUT)/fg_usermap

$(OUT):
	mkdir -p $(OUT)

$(OUT)/fg_jni.so: $(FG_SRC) src/jni/fg_jni.c $(FG_SRC:.c=.h) | $(OUT)
	cc -Wall -O2 -fPIC -pthread -shared \
	  -I$(JAVA_HOME)/include -I$(JAVA_HOME)/include/linux \
	  -Isrc/fg \
	  -o $@ src/jni/fg_jni.c $(FG_SRC)

$(OUT)/fg_usermap: src/fg/fg_usermap.c src/fg/fg_nsmap.c src/fg/fg_nsmap.h | $(OUT)
	cc -Wall -O2 -Isrc/fg -o $@ src/fg/fg_usermap.c src/fg/fg_nsmap.c

$(OUT)/fg_vmm: src/vmm/fg_vmm.c src/fg/fg_tap.c src/fg/fg_root.c src/fg/fg_nsmap.c src/fg/fg_tap.h src/fg/fg_root.h src/fg/fg_nsmap.h src/vmm/include/libkrun.h src/vmm/include/libkrun_init.h | $(OUT)
	cc -Wall -O2 -pthread -Isrc/vmm/include -Isrc/fg \
	  -o $@ src/vmm/fg_vmm.c src/fg/fg_tap.c src/fg/fg_root.c src/fg/fg_nsmap.c \
	  -L$(LIBDIR) -Wl,--no-as-needed \
	  -l:libkrun.so.2 -l:libkrun_init.so.0 -l:libkrunfw.so.6 \
	  -Wl,--as-needed -rdynamic \
	  -Wl,-rpath,$(abspath $(LIBDIR)) -Wl,-rpath,'$$ORIGIN'

clean:
	rm -rf $(OUT)
