/*
 * Copyright (c) 2026 bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

use std::ffi::c_int;
use std::ptr;
use std::slice;

use boring::hash::MessageDigest;
use boring::pkey::PKey;
use boring::sha::Sha256;
use boring::ssl::{SslAlert, SslContextBuilder, SslMethod, SslOptions, SslVerifyError, SslVerifyMode};
use boring::x509::X509;

pub use quiche::*;

const VERIFY_MODE_NONE: i32 = 0;
const VERIFY_MODE_CHAIN: i32 = 1;
const VERIFY_MODE_FINGERPRINT: i32 = 2;
const VERIFY_MODE_ACCEPT_SELF_SIGNED: i32 = 3;

const ERR_UNKNOWN_VERSION: c_int = -3;
const ERR_TLS_FAIL: c_int = -10;

unsafe fn optional_slice<'a>(ptr: *const u8, len: usize) -> quiche::Result<Option<&'a [u8]>> {
    if ptr.is_null() {
        if len != 0 {
            return Err(quiche::Error::TlsFail);
        }
        return Ok(None);
    }
    if len == 0 {
        return Err(quiche::Error::TlsFail);
    }
    Ok(Some(slice::from_raw_parts(ptr, len)))
}

#[cfg(not(windows))]
fn load_system_roots(builder: &mut SslContextBuilder) -> quiche::Result<()> {
    builder
        .set_default_verify_paths()
        .map_err(|_| quiche::Error::TlsFail)
}

#[cfg(windows)]
fn load_system_roots(builder: &mut SslContextBuilder) -> quiche::Result<()> {
    use windows_sys::Win32::Security::Cryptography::{
        CertCloseStore, CertEnumCertificatesInStore, CertFreeCertificateContext,
        CertOpenSystemStoreA,
    };

    unsafe {
        let store_name = b"Root\0";
        let sys_store = CertOpenSystemStoreA(0, store_name.as_ptr());
        if sys_store.is_null() {
            return Err(quiche::Error::TlsFail);
        }

        let cert_store = builder.cert_store_mut();
        let mut ctx_p = CertEnumCertificatesInStore(sys_store, ptr::null());
        while !ctx_p.is_null() {
            let der = slice::from_raw_parts(
                (*ctx_p).pbCertEncoded,
                (*ctx_p).cbCertEncoded as usize,
            );
            if let Ok(cert) = X509::from_der(der) {
                let _ = cert_store.add_cert(&cert);
            }
            ctx_p = CertEnumCertificatesInStore(sys_store, ctx_p);
        }

        CertFreeCertificateContext(ctx_p);
        CertCloseStore(sys_store, 0);
    }

    Ok(())
}

fn policy_session_id_context(
    verify_mode: i32,
    require_peer_cert: bool,
    use_system_verify_paths: bool,
    verify_ders: &[Vec<u8>],
    expected_fingerprint: Option<&[u8]>,
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(b"boson-quiche-sid-ctx-v1\0");
    hasher.update(&verify_mode.to_be_bytes());
    hasher.update(&[u8::from(require_peer_cert), u8::from(use_system_verify_paths)]);
    hasher.update(&(verify_ders.len() as u64).to_be_bytes());
    for der in verify_ders {
        hasher.update(&(der.len() as u64).to_be_bytes());
        hasher.update(der);
    }
    if let Some(fp) = expected_fingerprint {
        hasher.update(&[1u8]);
        hasher.update(&(fp.len() as u64).to_be_bytes());
        hasher.update(fp);
    } else {
        hasher.update(&[0u8]);
    }
    hasher.finish()
}

fn build_tls_config(
    version: u32,
    cert_pem: Option<&[u8]>,
    key_pem: Option<&[u8]>,
    verify_pem: Option<&[u8]>,
    use_system_verify_paths: bool,
    verify_mode: i32,
    require_peer_cert: bool,
    expected_fingerprint: Option<&[u8]>,
) -> quiche::Result<quiche::Config> {
    if cert_pem.is_some() != key_pem.is_some() {
        return Err(quiche::Error::TlsFail);
    }

    let mut builder = SslContextBuilder::new(SslMethod::tls()).map_err(|_| quiche::Error::TlsFail)?;

    if let (Some(cert_bytes), Some(key_bytes)) = (cert_pem, key_pem) {
        let certs = X509::stack_from_pem(cert_bytes).map_err(|_| quiche::Error::TlsFail)?;
        let mut iter = certs.into_iter();
        let leaf = iter.next().ok_or(quiche::Error::TlsFail)?;
        builder
            .set_certificate(&leaf)
            .map_err(|_| quiche::Error::TlsFail)?;
        for extra in iter {
            builder
                .add_extra_chain_cert(extra)
                .map_err(|_| quiche::Error::TlsFail)?;
        }

        let key = PKey::private_key_from_pem(key_bytes).map_err(|_| quiche::Error::TlsFail)?;
        builder
            .set_private_key(&key)
            .map_err(|_| quiche::Error::TlsFail)?;
        builder
            .check_private_key()
            .map_err(|_| quiche::Error::TlsFail)?;
    }

    if use_system_verify_paths {
        load_system_roots(&mut builder)?;
    }

    let mut verify_ders: Vec<Vec<u8>> = Vec::new();
    if let Some(ca_bytes) = verify_pem {
        let ca_certs = X509::stack_from_pem(ca_bytes).map_err(|_| quiche::Error::TlsFail)?;
        if ca_certs.is_empty() {
            return Err(quiche::Error::TlsFail);
        }
        let store = builder.cert_store_mut();
        for cert in &ca_certs {
            store.add_cert(cert).map_err(|_| quiche::Error::TlsFail)?;
            verify_ders.push(cert.to_der().map_err(|_| quiche::Error::TlsFail)?);
        }
        verify_ders.sort();
        verify_ders.dedup();
    }

    match verify_mode {
        VERIFY_MODE_NONE => {
            if require_peer_cert || expected_fingerprint.is_some() {
                return Err(quiche::Error::TlsFail);
            }
            builder.set_verify(SslVerifyMode::NONE);
        }
        VERIFY_MODE_CHAIN => {
            if expected_fingerprint.is_some() {
                return Err(quiche::Error::TlsFail);
            }
            let mode = if require_peer_cert {
                SslVerifyMode::PEER | SslVerifyMode::FAIL_IF_NO_PEER_CERT
            } else {
                SslVerifyMode::PEER
            };
            builder.set_verify(mode);
        }
        VERIFY_MODE_FINGERPRINT => {
            if !require_peer_cert {
                return Err(quiche::Error::TlsFail);
            }
            let fp_slice = expected_fingerprint.ok_or(quiche::Error::TlsFail)?;
            let expected: [u8; 32] = fp_slice
                .try_into()
                .map_err(|_| quiche::Error::TlsFail)?;
            // Disable TLS session tickets so resumption cannot bypass the pinned fingerprint
            // callback on either clients or servers.
            builder.set_options(SslOptions::NO_TICKET);
            let mode = SslVerifyMode::PEER | SslVerifyMode::FAIL_IF_NO_PEER_CERT;
            builder.set_custom_verify_callback(mode, move |ssl| {
                let cert = ssl
                    .peer_certificate()
                    .ok_or(SslVerifyError::Invalid(SslAlert::BAD_CERTIFICATE))?;
                let digest = cert
                    .digest(MessageDigest::sha256())
                    .map_err(|_| SslVerifyError::Invalid(SslAlert::INTERNAL_ERROR))?;
                let actual = digest.as_ref();
                if actual.len() != 32 {
                    return Err(SslVerifyError::Invalid(SslAlert::INTERNAL_ERROR));
                }
                let mut diff: u8 = 0;
                for (a, b) in actual.iter().zip(expected.iter()) {
                    diff |= a ^ b;
                }
                if diff == 0 {
                    Ok(())
                } else {
                    Err(SslVerifyError::Invalid(SslAlert::BAD_CERTIFICATE))
                }
            });
        }
        VERIFY_MODE_ACCEPT_SELF_SIGNED => {
            if !require_peer_cert || expected_fingerprint.is_some() {
                return Err(quiche::Error::TlsFail);
            }
            let mode = SslVerifyMode::PEER | SslVerifyMode::FAIL_IF_NO_PEER_CERT;
            builder.set_custom_verify_callback(mode, |ssl| {
                if ssl.peer_certificate().is_some() {
                    Ok(())
                } else {
                    Err(SslVerifyError::Invalid(SslAlert::BAD_CERTIFICATE))
                }
            });
        }
        _ => return Err(quiche::Error::TlsFail),
    }

    // Bind TLS session tickets to the active peer-verification policy so shared ticket keys
    // cannot cross-resume sessions established under weaker or different client-cert rules.
    let sid_ctx = policy_session_id_context(
        verify_mode,
        require_peer_cert,
        use_system_verify_paths,
        &verify_ders,
        expected_fingerprint,
    );
    builder
        .set_session_id_context(&sid_ctx)
        .map_err(|_| quiche::Error::TlsFail)?;

    quiche::Config::with_boring_ssl_ctx_builder(version, builder)
}

#[no_mangle]
pub unsafe extern "C" fn boson_quiche_config_new_tls(
    version: u32,
    cert_pem: *const u8,
    cert_pem_len: usize,
    key_pem: *const u8,
    key_pem_len: usize,
    verify_pem: *const u8,
    verify_pem_len: usize,
    use_system_verify_paths: bool,
    verify_mode: i32,
    require_peer_cert: bool,
    expected_fingerprint: *const u8,
    expected_fingerprint_len: usize,
    out_error: *mut c_int,
) -> *mut quiche::Config {
    let result = (|| {
        let cert = optional_slice(cert_pem, cert_pem_len)?;
        let key = optional_slice(key_pem, key_pem_len)?;
        let verify = optional_slice(verify_pem, verify_pem_len)?;
        let fp = optional_slice(expected_fingerprint, expected_fingerprint_len)?;
        build_tls_config(
            version,
            cert,
            key,
            verify,
            use_system_verify_paths,
            verify_mode,
            require_peer_cert,
            fp,
        )
    })();

    match result {
        Ok(config) => {
            if !out_error.is_null() {
                *out_error = 0;
            }
            Box::into_raw(Box::new(config))
        }
        Err(err) => {
            if !out_error.is_null() {
                *out_error = match err {
                    quiche::Error::UnknownVersion => ERR_UNKNOWN_VERSION,
                    _ => ERR_TLS_FAIL,
                };
            }
            ptr::null_mut()
        }
    }
}
