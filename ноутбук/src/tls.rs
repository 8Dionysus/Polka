//! Взаимный TLS: сертификаты самоподписанные, доверие держится на отпечатках, а не на центрах.
use crate::config::{hex, state_dir, write_private};
use anyhow::Result;
use aws_lc_rs::digest;
use rustls::{
    DigitallySignedStruct, DistinguishedName, ServerConfig, SignatureScheme,
    client::danger::HandshakeSignatureValid,
    crypto::{CryptoProvider, verify_tls12_signature, verify_tls13_signature},
    pki_types::{CertificateDer, PrivateKeyDer, UnixTime},
    server::danger::{ClientCertVerified, ClientCertVerifier},
};
use std::{fs, sync::Arc};

pub struct Identity {
    pub cert: CertificateDer<'static>,
    key: PrivateKeyDer<'static>,
}

pub fn fingerprint(cert: &[u8]) -> String {
    hex(digest::digest(&digest::SHA256, cert).as_ref())
}

impl Identity {
    pub fn load_or_create() -> Result<Self> {
        let (c, k) = (state_dir().join("server.crt"), state_dir().join("server.key"));
        if !c.exists() || !k.exists() {
            let key = rcgen::KeyPair::generate()?;
            let mut p = rcgen::CertificateParams::new(vec!["polka".into()])?;
            p.distinguished_name.push(rcgen::DnType::CommonName, "polka");
            p.not_after = rcgen::date_time_ymd(2100, 1, 1);
            let cert = p.self_signed(&key)?;
            write_private(&k, &key.serialize_der())?;
            write_private(&c, cert.der())?;
        }
        Ok(Self {
            cert: CertificateDer::from(fs::read(c)?),
            key: PrivateKeyDer::try_from(fs::read(k)?).map_err(|e| anyhow::anyhow!("ключ: {e}"))?,
        })
    }

    pub fn server_config(&self) -> Result<Arc<ServerConfig>> {
        let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
        let mut cfg = ServerConfig::builder_with_provider(provider.clone())
            .with_protocol_versions(&[&rustls::version::TLS13])?
            .with_client_cert_verifier(Arc::new(AnyKey(provider)))
            .with_single_cert(vec![self.cert.clone()], self.key.clone_key())?;
        cfg.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
        cfg.max_fragment_size = None;
        Ok(Arc::new(cfg))
    }
}

/// Проверяет, что телефон владеет своим ключом. Знаком ли этот ключ, решает слой выше:
/// незнакомому доступен только вход по приглашению.
#[derive(Debug)]
struct AnyKey(Arc<CryptoProvider>);

impl ClientCertVerifier for AnyKey {
    fn root_hint_subjects(&self) -> &[DistinguishedName] { &[] }
    fn verify_client_cert(&self, _: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: UnixTime)
        -> Result<ClientCertVerified, rustls::Error> { Ok(ClientCertVerified::assertion()) }
    fn verify_tls12_signature(&self, m: &[u8], c: &CertificateDer<'_>, d: &DigitallySignedStruct)
        -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls12_signature(m, c, d, &self.0.signature_verification_algorithms)
    }
    fn verify_tls13_signature(&self, m: &[u8], c: &CertificateDer<'_>, d: &DigitallySignedStruct)
        -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(m, c, d, &self.0.signature_verification_algorithms)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.signature_verification_algorithms.supported_schemes()
    }
}
