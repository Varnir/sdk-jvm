plugins {
    kotlin("jvm") version "2.0.21"
    `java-library`
}

group = "site.varnir"
version = "0.10.0"

repositories {
    mavenCentral()
}

dependencies {
    // Canonical JSON, transaction building, and ALL signing - post-quantum
    // and, since 0.2.0, classical secp256k1 with RFC 6979 and low-S. NOT
    // reimplemented here: see the README for why a second byte-exact signing
    // implementation is a liability rather than independence.
    // On Maven Central since 1.0.0, under the renamed artifact `activeledger`
    // (it was `activeledger-sdk` on the GitHub-release ivy path).
    api("io.github.activeledger:activeledger:1.0.0")

    // Two jobs. Deriving a public key from a private one - the one thing
    // upstream does not offer, since its fromKeys takes both halves - and
    // supplying the BouncyCastle that upstream itself needs at runtime.
    //
    // Upstream now declares bcprov 1.85.2 itself, so this line is no longer
    // the only thing putting BouncyCastle on the classpath - but it stays,
    // because Signing.kt imports BouncyCastle types directly for key
    // derivation and a transitive dependency is not a contract.
    //
    // THE VERSION IS STILL WORTH KNOWING. Upstream's post-quantum keygen calls
    // org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator, and that class
    // moved. Verified by unzipping the published jars rather than inferred:
    //
    //   <= 1.78.1  absent entirely
    //      1.81    org.bouncycastle.pqc.crypto.mldsa only
    //      1.83    org.bouncycastle.pqc.crypto.mldsa only
    //      1.84    RELOCATED to org.bouncycastle.crypto.generators  <- the floor
    //
    // Below 1.84 every PQ key generation dies with NoClassDefFoundError. We
    // pin 1.86 because it is current, but 1.84 is the real minimum.
    //
    // We found it by crashing, back when this resolved a bare JAR and
    // upstream's declarations never reached Gradle at all. Now that the
    // .module is published the floor is upstream's to state, and 1.85.2 is
    // comfortably above it.
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")

    // Reading ledger documents and REST responses. Upstream's JsonObject
    // BUILDS canonical JSON but does not parse, and the client has to read
    // streams, books and API bodies - so a parser is needed in main, not only
    // in tests.
    //
    // Gson rather than kotlinx.serialization: these documents are schemaless
    // (a field can be absent on an older stream, or a string where a later
    // revision writes a number), which suits a tree model far better than
    // generated serialisers. It is also already the parser the vectors use, so
    // the port carries one JSON library rather than two.
    implementation("com.google.code.gson:gson:2.11.0")

    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
}

// The golden vectors are generated from the TypeScript client and shared by
// every port. They are copied in from the Python SDK at build time rather
// than duplicated here: two copies would drift, and the whole point of these
// files is that all implementations are pinned to ONE set of bytes.
//
// Regenerate (in the Varnir monorepo, which keeps the generators):
//   pnpm --filter @varnir/chain-client build
//   cd <the TypeScript SDK's folder>
//   npx tsx ../sdk-python/tests/vectors/generate.ts > ../sdk-python/tests/vectors/core.json
val sharedVectors = layout.projectDirectory.file("vectors/core.json")
val sharedRequestVectors = layout.projectDirectory.file("vectors/requests.json")
val sharedFailoverVectors = layout.projectDirectory.file("vectors/failover.json")
val sharedReadbackVectors = layout.projectDirectory.file("vectors/readback.json")
val sharedBitcoinVectors = layout.projectDirectory.file("vectors/bitcoin.json")
val sharedAddressVectors = layout.projectDirectory.file("vectors/addresses.json")
val sharedTenantTagVectors = layout.projectDirectory.file("vectors/tenant-tag.json")
// The tenant deposit fee (DepositFeeVectorTest).
val sharedDepositFeeVectors = layout.projectDirectory.file("vectors/deposit-fee.json")
// Invoices on the ledger: ids, index keys, next-free amounts, the create/cancel bytes (InvoiceVectorTest).
val sharedInvoiceVectors = layout.projectDirectory.file("vectors/invoices.json")
// The invoice follow-ups: entry umids, tenancy terms and creates, deposit minimums (InvoiceFollowupVectorTest).
val sharedInvoiceFollowupVectors = layout.projectDirectory.file("vectors/invoices-followups.json")
// Paying a hub invoice from a balance: the payinvoice bytes and the pre-sign refusals (PayInvoiceVectorTest).
val sharedPayInvoiceVectors = layout.projectDirectory.file("vectors/pay-invoice.json")
// Paying a tenancy invoice, or paying as a tenancy member (PayInvoiceVectorTest).
val sharedPayInvoiceTenancyVectors = layout.projectDirectory.file("vectors/pay-invoice-tenancy.json")
// M-B: a member's invoice payment with tag-free fees on, the switch read, the proposal's invoice, the confirm (PayInvoiceMbVectorTest).
val sharedPayInvoiceMbVectors = layout.projectDirectory.file("vectors/pay-invoice-mb.json")
// Social recovery with guardian identities: builders, refusals, the effective config, every client flow's bytes (RecoveryGuardianVectorTest).
val sharedRecoveryGuardianVectors = layout.projectDirectory.file("vectors/recovery-guardian.json")
// What a method RETURNS or throws for scripted answers, and every request it makes (ResultVectorTest).
val sharedResultVectors = layout.projectDirectory.file("vectors/results.json")
// The network registry the chain table reads (Networks.kt). It ships in the
// main jar, taken from the same shared place: generate.ts writes it from
// @varnir/network-codes next to core.json.
val sharedNetworks = layout.projectDirectory.file("vectors/networks.json")

tasks.named<ProcessResources>("processResources") {
    from(sharedNetworks)
    doFirst {
        require(sharedNetworks.asFile.exists()) {
            "shared network registry missing at ${sharedNetworks.asFile} - see the comment above"
        }
    }
}

tasks.named<ProcessResources>("processTestResources") {
    from(sharedVectors)
    from(sharedRequestVectors)
    from(sharedFailoverVectors)
    from(sharedReadbackVectors)
    from(sharedBitcoinVectors)
    from(sharedAddressVectors)
    from(sharedTenantTagVectors)
    from(sharedDepositFeeVectors)
    from(sharedResultVectors)
    from(sharedInvoiceVectors)
    from(sharedInvoiceFollowupVectors)
    from(sharedPayInvoiceVectors)
    from(sharedPayInvoiceTenancyVectors)
    from(sharedPayInvoiceMbVectors)
    from(sharedRecoveryGuardianVectors)
    // Fail loudly rather than run a conformance suite against nothing: a
    // missing vector file would otherwise show up as a passing test that
    // checked zero cases.
    doFirst {
        require(sharedVectors.asFile.exists()) {
            "shared vectors missing at ${sharedVectors.asFile} - see the comment above"
        }
        require(sharedRequestVectors.asFile.exists()) {
            "shared request vectors missing at ${sharedRequestVectors.asFile} - see the comment above"
        }
        require(sharedFailoverVectors.asFile.exists()) {
            "shared failover vectors missing at ${sharedFailoverVectors.asFile} - see the comment above"
        }
        require(sharedReadbackVectors.asFile.exists()) {
            "shared readback vectors missing at ${sharedReadbackVectors.asFile} - see generate-readback.ts"
        }
        require(sharedAddressVectors.asFile.exists()) {
            "shared address vectors missing at ${sharedAddressVectors.asFile} - see generate-addresses.ts"
        }
        require(sharedTenantTagVectors.asFile.exists()) {
            "shared tenant-tag vectors missing at ${sharedTenantTagVectors.asFile} - see generate-tenant-tag.ts"
        }
        require(sharedDepositFeeVectors.asFile.exists()) {
            "shared deposit-fee vectors missing at ${sharedDepositFeeVectors.asFile} - see generate-deposit-fee.ts"
        }
        require(sharedResultVectors.asFile.exists()) {
            "shared result vectors missing at ${sharedResultVectors.asFile} - see generate-results.ts"
        }
        require(sharedInvoiceVectors.asFile.exists()) {
            "shared invoice vectors missing at ${sharedInvoiceVectors.asFile} - see generate-invoices.ts"
        }
        require(sharedInvoiceFollowupVectors.asFile.exists()) {
            "shared invoice follow-up vectors missing at ${sharedInvoiceFollowupVectors.asFile} - see generate-invoices-followups.ts"
        }
        require(sharedPayInvoiceVectors.asFile.exists()) {
            "shared pay-invoice vectors missing at ${sharedPayInvoiceVectors.asFile} - see generate-pay-invoice.ts"
        }
        require(sharedPayInvoiceTenancyVectors.asFile.exists()) {
            "shared pay-invoice tenancy vectors missing at ${sharedPayInvoiceTenancyVectors.asFile} - see generate-pay-invoice-tenancy.ts"
        }
        require(sharedPayInvoiceMbVectors.asFile.exists()) {
            "shared M-B pay-invoice vectors missing at ${sharedPayInvoiceMbVectors.asFile} - see generate-pay-invoice-mb.ts"
        }
        require(sharedRecoveryGuardianVectors.asFile.exists()) {
            "shared recovery vectors missing at ${sharedRecoveryGuardianVectors.asFile} - see generate-recovery-guardian.ts"
        }
        require(sharedBitcoinVectors.asFile.exists()) {
            "shared bitcoin vectors missing at ${sharedBitcoinVectors.asFile} - see generate-bitcoin.ts"
        }
    }
}
