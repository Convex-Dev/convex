package convex.gui.keys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;

import javax.swing.JButton;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.BIP39;
import convex.core.crypto.SLIP10;
import convex.core.data.Blob;

/** Tests how the key generation panel uses the derivation path. Needs no display. */
public class KeyGenPathTest {

	@Test
	public void testDerivationPaths() throws Exception {
		SwingUtilities.invokeAndWait(()->{
			KeyGenPanel panel=new KeyGenPanel(null);

			checkKey(panel,"m/44/864/0/0/0",44,864,0,0,0);
			checkRejected(panel,"44/864/0/0/0");
			checkKey(panel,"m/44'/864'/0'/0'/1'",44,864,0,0,1);
			checkRejected(panel,"m/44/");
			checkKey(panel,"m");
			checkRejected(panel,"");
		});
	}

	/** The panel offers the key at the given path elements */
	private static void checkKey(KeyGenPanel panel, String path, int... elements) {
		generate(panel,path);
		Blob seed=BIP39.getSeed(panel.mnemonicArea.getText(),"");
		AKeyPair expected=SLIP10.deriveKeyPair(seed,elements);
		assertEquals(expected.getSeed().toHexString(),panel.privateKeyArea.getText(),path);
		assertEquals("0x"+expected.getAccountKey().toChecksumHex(),panel.publicKeyArea.getText(),path);
		assertTrue(panel.addWalletButton.isEnabled(),path);
	}

	/** The panel offers no key, and none is left over from the last valid path */
	private static void checkRejected(KeyGenPanel panel, String path) {
		generate(panel,path);
		assertEquals("<invalid derivation path>",panel.derivedKeyArea.getText(),path);
		assertEquals("<invalid derivation path>",panel.privateKeyArea.getText(),path);
		assertEquals("<enter valid private key>",panel.publicKeyArea.getText(),path);
		assertFalse(panel.addWalletButton.isEnabled(),path);
	}

	private static void generate(KeyGenPanel panel, String path) {
		panel.derivationArea.setText(path);
		assertTrue(clickGenerate(panel),"No Generate button");
	}

	private static boolean clickGenerate(Container container) {
		for (Component c: container.getComponents()) {
			if ((c instanceof JButton b)&&"Generate".equals(b.getText())) {
				b.doClick(0);
				return true;
			}
			if ((c instanceof Container child)&&clickGenerate(child)) return true;
		}
		return false;
	}
}
