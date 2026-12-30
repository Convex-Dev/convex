package convex.cli.key;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.GeneralSecurityException;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.ResourceLockTarget;

import convex.cli.CLTester;
import convex.cli.ExitCodes;
import convex.cli.Helpers;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.PEMTools;
import convex.core.data.AccountKey; 

// Each class reuses one keystore; concurrent rewrites would lose keys.
@ResourceLock(value="KeyImportTest.keystore", target=ResourceLockTarget.CHILDREN)
public class KeyImportTest {

	private static final char[] KEYSTORE_PASSWORD = "testPassword".toCharArray();
	private static final char[] IMPORT_PASSPHRASE = "testImportPassphrase".toCharArray();
	
	private static final String KEY_PASSWORD="testPass";
	
	private static final File KEYSTORE_FILE;
	private static final String KEYSTORE_FILENAME;
	static {
		try {
			KEYSTORE_FILE=Helpers.createTempKeystore("tempKeystore", KEYSTORE_PASSWORD);
			KEYSTORE_FILENAME = KEYSTORE_FILE.getAbsolutePath();
		} catch (IOException | GeneralSecurityException e) {
			throw new Error(e);
		}
	}	

	@AfterAll
	static void deleteTemporaryKeystore() throws IOException {
		Files.deleteIfExists(KEYSTORE_FILE.toPath());
	}

	@Test
	public void testKeyImportPEM() throws GeneralSecurityException {
	 
		AKeyPair keyPair = AKeyPair.generate();
		AccountKey accountKey=keyPair.getAccountKey();
		String pemText = PEMTools.encryptPrivateKeyToPEM(keyPair, IMPORT_PASSPHRASE);
 
		CLTester tester =  CLTester.run(
			"key", 
			"import",
			"--type","pem",
			"-n",
			"--storepass", new String(KEYSTORE_PASSWORD), 
			"--keystore", KEYSTORE_FILENAME, 
			"--text", pemText, 
			"--passphrase",new String(IMPORT_PASSPHRASE),
			"--keypass", new String(KEY_PASSWORD)
		);
		tester.assertExitCode(ExitCodes.SUCCESS);

		CLTester t2=CLTester.run(
				"key" , 
				"list",
				"--storepass", new String(KEYSTORE_PASSWORD), 
				"--keystore", KEYSTORE_FILENAME);
		
		tester.assertExitCode(ExitCodes.SUCCESS);
		assertTrue(t2.getOutput().contains(accountKey.toHexString()));
	}
	
	@Test
	public void testKeyImportSeed() {
		AKeyPair keyPair = AKeyPair.createSeeded(101);
		AccountKey accountKey=keyPair.getAccountKey();

		CLTester tester =  CLTester.run(
			"key", 
			"import",
			"--type","seed",
			"--keystore", KEYSTORE_FILENAME, 
			"--text", keyPair.getSeed().toString(), 
			"--keypass", KEY_PASSWORD, 
			"--passphrase", new String("") // BIP39 password, ignored
		);
		tester.assertExitCode(ExitCodes.SUCCESS);
		
		// Should give Ed25519 Seed: 616421a4ea27c65919faa5555e923f6005d76695c7d9ba0fe2a484b90e23de89

		CLTester t2=CLTester.run(
				"key" , 
				"list",
				"--storepass", new String(KEYSTORE_PASSWORD), 
				"--keystore", KEYSTORE_FILENAME);
		
		tester.assertExitCode(ExitCodes.SUCCESS);
		assertTrue(t2.getOutput().contains(accountKey.toHexString()));
	}
	
	@Test
	public void testBadDerivationPath() throws IOException {
		CLTester imported=CLTester.run("key","import","-n","--type","bip39",
			"--storepass", new String(KEYSTORE_PASSWORD),
			"--keystore", KEYSTORE_FILENAME,
			"--keypass",KEY_PASSWORD,
			"--path","44/864/0/0/0",
			"--text", "elder mail trick garage hour enjoy attack fringe problem motion poem security caught false penalty",
			"--passphrase", "");
		imported.assertExitCode(ExitCodes.USAGE);

		// Must fail before a mnemonic is written
		File mnemonic=new File(KEYSTORE_FILENAME+".mnemonic");
		CLTester generated=CLTester.run("key","generate","-n",
			"--storepass", new String(KEYSTORE_PASSWORD),
			"--keystore", KEYSTORE_FILENAME,
			"--keypass",KEY_PASSWORD,
			"--path","m/44/x",
			"--mnemonic-file",mnemonic.getPath(),
			"--passphrase", "");
		generated.assertExitCode(ExitCodes.USAGE);
		assertTrue(!mnemonic.exists());
	}

	@Test
	public void testDerivationPathSpelling() {
		String plain=importWithPath("m/44/864/0/0/0");
		assertEquals(plain,importWithPath("m/44'/864'/0'/0'/0'"));
		assertNotEquals(plain,importWithPath("m"));
	}

	private static String importWithPath(String path) {
		CLTester tester=CLTester.run("key","import","-n","--type","bip39",
			"--storepass", new String(KEYSTORE_PASSWORD),
			"--keystore", KEYSTORE_FILENAME,
			"--keypass",KEY_PASSWORD,
			"--path",path,
			"--text", "elder mail trick garage hour enjoy attack fringe problem motion poem security caught false penalty",
			"--passphrase", "");
		tester.assertExitCode(ExitCodes.SUCCESS);
		return tester.getOutput().trim();
	}

	@Test
	public void testMnemonicFileRoundTrip() throws IOException {
		File mnemonic=new File(KEYSTORE_FILENAME+".backup");
		try {
			CLTester generated=CLTester.run("key","generate","-n",
				"--storepass", new String(KEYSTORE_PASSWORD),
				"--keystore", KEYSTORE_FILENAME,
				"--keypass",KEY_PASSWORD,
				"--mnemonic-file",mnemonic.getPath(),
				"--passphrase", "");
			generated.assertExitCode(ExitCodes.SUCCESS);

			// The file ends with a newline, which must not change the key
			CLTester imported=CLTester.run("key","import","-n","--type","bip39",
				"--storepass", new String(KEYSTORE_PASSWORD),
				"--keystore", KEYSTORE_FILENAME,
				"--keypass",KEY_PASSWORD,
				"-i",mnemonic.getPath(),
				"--passphrase", "");
			imported.assertExitCode(ExitCodes.SUCCESS);
			assertEquals(generated.getOutput().trim(),imported.getOutput().trim());
		} finally {
			Files.deleteIfExists(mnemonic.toPath());
		}
	}

	/**
	 * BIP39 Import test
	 * Example case generated using excellent tool: https://iancoleman.io/bip39/
	 */
	@Test
	public void testKeyImportBIP39() {

		CLTester tester =  CLTester.run(
			"key", 
			"import",
			"--type","bip39",
			"--storepass", new String(KEYSTORE_PASSWORD), 
			"--keystore", KEYSTORE_FILENAME, 
			"--keypass",KEY_PASSWORD,
			"--path","m", // test with the BIP 39 root seed
			"--text", "elder mail trick garage hour enjoy attack fringe problem motion poem security caught false penalty", 
			"--passphrase", new String("")
		);
		tester.assertExitCode(ExitCodes.SUCCESS);

		CLTester t2=CLTester.run(
				"key" , 
				"list",
				"--storepass", new String(KEYSTORE_PASSWORD), 
				"--keystore", KEYSTORE_FILENAME);
		
		assertEquals(ExitCodes.SUCCESS,t2.getResult());
		String output=t2.getOutput();
		// For private seed 0fe73e40845f24ecba903a1403c0374214c150c721e13b218359ae852d110098
		assertTrue(output.contains("359562fef6063132699e5e51aa741943c712712be1c2783b61aa2d6f3b42aa44".toLowerCase()));
	}
}
