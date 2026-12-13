//! Generate Kotlin bindings for a built cdylib (library mode).
//! Usage: uniffi-gen <path-to-libslotify_engine.so> <out-dir>
use uniffi_bindgen::bindings::KotlinBindingGenerator;
use uniffi_bindgen::library_mode::generate_bindings;
use uniffi_bindgen::EmptyCrateConfigSupplier;

fn main() {
    let mut args = std::env::args().skip(1);
    let lib = args.next().expect("usage: uniffi-gen <lib> <out-dir>");
    let out = args.next().expect("usage: uniffi-gen <lib> <out-dir>");

    generate_bindings(
        camino::Utf8Path::new(&lib),
        None,
        &KotlinBindingGenerator,
        &EmptyCrateConfigSupplier,
        None,
        camino::Utf8Path::new(&out),
        false,
    )
    .expect("bindgen failed");
    println!("kotlin bindings → {out}");
}
