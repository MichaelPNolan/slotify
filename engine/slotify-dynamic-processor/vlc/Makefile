# Build VLC 3 audio-filter plugin against system libvlc + Rust cdylib.
#
#   make && make install
#
# Critical: compile with pkg-config `vlc-plugin` flags so `__PLUGIN__` is set
# and the entry symbol becomes `vlc_entry__3_0_0f` (not `vlc_entry__MODULE_NAME`).

RUST_DIR := ../..
TARGET_DIR := $(RUST_DIR)/target/release
PLUGIN := libslotify_dynamics_plugin.so

CC ?= gcc
# -D__PLUGIN__ + MODULE_SYMBOL path → vlc_entry__3_0_0f (VLC can load it)
CFLAGS := $(shell pkg-config --cflags vlc-plugin) -O2 -fPIC -Wall -Wextra -I../include
LIBS := $(shell pkg-config --libs vlc-plugin)
LDFLAGS := -L$(TARGET_DIR) -lslotify_dynamic_processor -Wl,-rpath,$(abspath $(TARGET_DIR))

.PHONY: all clean install rust

all: rust $(PLUGIN)

rust:
	cd $(RUST_DIR) && cargo build -p slotify-dynamic-processor --release

$(PLUGIN): slotify_dynamics.c
	$(CC) $(CFLAGS) -shared -o $@ slotify_dynamics.c $(LDFLAGS) $(LIBS)

install: $(PLUGIN)
	mkdir -p $(HOME)/.local/lib/vlc/plugins/audio_filter
	cp -f $(PLUGIN) $(HOME)/.local/lib/vlc/plugins/audio_filter/
	cp -f $(TARGET_DIR)/libslotify_dynamic_processor.so \
		$(HOME)/.local/lib/vlc/plugins/audio_filter/
	# Refresh user cache — stale plugins.dat makes VLC skip/reject the module.
	/usr/lib/vlc/vlc-cache-gen $(HOME)/.local/lib/vlc/plugins || true
	@echo "installed + plugins.dat refreshed"

clean:
	rm -f $(PLUGIN)
