package convex.cli.key;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;

import convex.cli.CLIError;
import convex.cli.Constants;
import convex.cli.ExitCodes;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.BIP39;
import convex.core.crypto.SLIP10;
import convex.core.data.ABlob;
import convex.core.data.Blob;
import convex.core.data.Blobs;
import convex.core.data.Hash;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;


/**
 *
 * Convex key sub commands
 *
 *		convex.key.generate
 *
 *
 */
@Command(name="generate",
	aliases={"gen"},
	mixinStandardHelpOptions=true,
	description="Generate private key pair(s) in the currently configured keystore.")
public class KeyGenerate extends AKeyCommand {

	@Option(names="--count",
		defaultValue="" + Constants.KEY_GENERATE_COUNT,
		description="Number of keys to generate. Default: ${DEFAULT-VALUE}")
	private int count;
	
	@Option(names="--words",
			defaultValue="12",
			description="Number of words in BIP39 mnemonic. Default: ${DEFAULT-VALUE}")
		private int words;
	
	@Option(names={"--type"},
			defaultValue="bip39",
			description="Type of key generation. Supports random, bip39, entropy")
	private String type;
	
	@Option(names={"--path"},
			defaultValue=convex.core.Constants.DEFAULT_BIP39_PATH,
			description="Derivation path for SLIP-0010 when using BIP39. Default: ${DEFAULT-VALUE}")
	private String path;

	@Option(names="--mnemonic-file",
			description="Write BIP39 mnemonic(s) to a new owner-only file. Use '-' to explicitly write to stdout. Required non-interactively; defaults to the attached console.")
	private String mnemonicFilename;
	
	@Option(names="--passphrase",
			description="BIP39 passphrase. If not provided, will be requested from user (or assumed blank in non-interactive mode).")
	private String passphrase;
	
	@Option(names = { "-p","--keypass" },
			defaultValue = "${env:CONVEX_KEY_PASSWORD}",
			description = "Key pair password for generated key. Can specify with CONVEX_KEY_PASSWORD.")
	protected char[] keyPassword;

	private AKeyPair generateKeyPair(SecretOutput mnemonicOutput) {
		if ("bip39".equals(type)) {
			if (words<12) {
				paranoia("Can't use less than 12 BIP39 words in strict security mode");
			}
			
			String mnemonic=BIP39.createSecureMnemonic(words);
			mnemonicOutput.write(mnemonic,"BIP39 mnemonic generated with "+words+" words:");
			if (passphrase==null) {
				if (isInteractive()) {
					passphrase=new String(readPassword("Enter BIP39 passphrase: "));
				} else {
					paranoia("Passphrase must be explicity provided");
					passphrase="";
				}
			}
			if (passphrase.isBlank()) {
				paranoia("Cannot use an empty BIP39 passphrase for key generation with strict security");
			}
			Blob bipseed = BIP39.getSeed(mnemonic, passphrase);
			AKeyPair result=SLIP10.deriveKeyPair(bipseed, path);
			return result;
		} else if ("random".equals(type)) {
			return AKeyPair.generate();
		} else if ("entropy".equals(type)) {
			if (!isInteractive()) throw new CLIError(ExitCodes.USAGE,"Entropy based genration requires interactive mode");
			inform("Press some random keys to generate entropy. Press ENTER to finish.");
			Hash h=Blob.createRandom(new SecureRandom(), 64).getContentHash();
			while (true) {
				try {
					int c=System.console().reader().read();
					ABlob entropy=Blobs.forLong(c).append(Blobs.forLong(System.currentTimeMillis()));
					h=h.append(entropy).getContentHash();
					informWarning(h.getContentHash().toHexString());
					if ((c=='\r')||(c=='\n')) break;
				} catch (IOException e) {
					throw new CLIError(ExitCodes.IOERR,"Unable to collect entropy");
				}
			}
			return AKeyPair.create(h.toFlatBlob());
		} else {
			throw new CLIError(ExitCodes.USAGE,"Unsupported key generation type: "+type);
		}
	}

	private SecretOutput prepareMnemonicOutput() {
		if (!"bip39".equals(type)) {
			if (mnemonicFilename!=null) {
				throw new CLIError(ExitCodes.USAGE,"--mnemonic-file is only valid with --type=bip39");
			}
			return null;
		}

		return SecretOutput.open(this,mnemonicFilename,"--mnemonic-file","BIP39 mnemonic");
	}
	
	@Override
	public void execute() {
		// check the number of keys to generate.
		if (count <= 0) {
			informWarning("No keys generated. Perhaps you want a positive --count ?");
			return;
		}
		
		// Check before any mnemonic is written or key stored
		if ("bip39".equals(type)&&(BIP39.parsePath(path)==null)) {
			throw new CLIError(ExitCodes.USAGE,"Invalid key derivation path: "+path);
		}

		storeMixin.ensureKeyStore();

		if (keyPassword==null) {
			if (isInteractive()) {
				keyPassword=readPassword("Enter password for generated key(s): ");
			} else if (isParanoid()) {
				throw new CLIError(ExitCodes.USAGE,
					"Password required in strict security mode. Use --keypass or CONVEX_KEY_PASSWORD environment variable.");
			} else {
				informWarning("No password provided - using empty password for key encryption.");
				keyPassword = new char[0];
			}
		}

		try {
			try (SecretOutput mnemonicOutput=prepareMnemonicOutput()) {
				for ( int index = 0; index < count; index ++) {
					AKeyPair kp=generateKeyPair(mnemonicOutput);

					String publicKeyHexString =  kp.getAccountKey().toHexString();
					inform("Generated key pair with public key: 0x"+kp.getAccountKey().toChecksumHex());

					storeMixin.addKeyPairToStore(kp, keyPassword);
					println(publicKeyHexString); // Output generated public key
				}
			}
		} finally {
			// Wipe the password only after ALL keys are stored, otherwise keys 2..n
			// would be encrypted with the wiped buffer contents.
			Arrays.fill(keyPassword, 'p');
		}
		storeMixin.saveKeyStore();
		informSuccess(count+ " key(s) generated and saved in store "+storeMixin.getStorePath());
	}
}
