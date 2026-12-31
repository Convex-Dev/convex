package convex.gui.dlfs;

import java.awt.EventQueue;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.filechooser.FileNameExtensionFilter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.util.Cleanup;
import convex.core.util.FileUtils;
import convex.core.util.Shutdown;
import convex.dlfs.DLFSDrive;
import convex.dlfs.DLFSDriveManager;
import convex.dlfs.DLFSDrives;
import convex.dlfs.DLFSRegion;
import convex.dlfs.DLFSServer;
import convex.etch.EtchStore;
import convex.gui.components.AbstractGUI;
import convex.gui.components.ActionButton;
import convex.gui.components.Toast;
import convex.gui.identity.ClaimedNames;
import convex.gui.identity.Identity;
import convex.gui.identity.Identity.Status;
import convex.gui.identity.IdentityPicker;
import convex.gui.identity.Names;
import convex.gui.keys.KeyAccess;
import convex.gui.keys.KeyRing;
import convex.gui.keys.NewKey;
import convex.gui.node.UserAddressBook;
import convex.gui.utils.Async;
import convex.gui.utils.Refresh;
import convex.gui.utils.SymbolIcon;
import convex.gui.utils.Toolkit;
import convex.lattice.LatticeContext;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSLattice;
import convex.lattice.fs.DLFileSystem;
import convex.lattice.fs.DLPath;
import convex.lattice.generic.MapLattice;
import convex.lattice.generic.OwnerLattice;
import convex.node.NodeConfig;
import convex.node.NodeServer;
import convex.node.RelayHost;
import net.miginfocom.swing.MigLayout;

/**
 * Data Lattice File System browser showcasing a {@link NodeServer} hosting
 * DLFS as a persistent lattice node with a WebDAV interface on top.
 *
 * <p>The browser runs a NodeServer backed by an Etch store (default
 * {@code ~/.convex/dlfs/dlfs.db}). The lattice uses an
 * {@link OwnerLattice} wrapping a {@link MapLattice} of
 * {@link DLFSLattice} — matching the {@code :fs} branch of
 * {@code Lattice.ROOT}.
 *
 * <p>Each drive belongs to an owner, one of the user's keys, whom the user picks. The
 * browser works on that owner's drives through {@link DLFSRegion#drives}, which
 * creates, opens and deletes them and signs each write with the owner's key. Until
 * the key is unlocked the drives are shown read-only, as are those of every owner
 * while none is picked. The browser and its node have no key of their own. Each drive
 * is shown through its component's {@link DLFSDrive#fileSystem}.
 *
 * <p>A WebDAV server starts alongside the viewer, serving the drives shown to other
 * programs on this computer, live and without a login. What it serves is read-only and
 * has nothing to sign with, until the user turns on changes through it. It then serves
 * the same drives as the viewer, signed by the owner, until the owner or the store changes.
 *
 * <p>The node runs locally, with no listener. The host retains edits every second
 * and writes them to disk every 30 seconds, and saves in full when it closes: when
 * the browser closes or switches store, and at JVM shutdown.
 */
@SuppressWarnings("serial")
public class DLFSBrowser extends AbstractGUI {

	private static final Logger log = LoggerFactory.getLogger(DLFSBrowser.class);

	/** Default store path */
	static final String DEFAULT_STORE_PATH = "~/.convex/dlfs/dlfs.db";

	/** Which keys sign for a drive's owner: the owner alone, as {@link DLFSRegion}'s standard rule has it */
	private static final DIDKeyAuthorizer OWNERS = DIDKeyAuthorizer.STRICT;

	/** Inner lattice: map of drive names to DLFS trees */
	static final MapLattice<AString, AVector<ACell>> DRIVES_MAP_LATTICE =
		MapLattice.create(DLFSLattice.INSTANCE);

	/** Outer lattice: owner-signed map of drives (matches Lattice.ROOT :fs) */
	static final OwnerLattice<AHashMap<AString, AVector<ACell>>> OWNER_LATTICE =
		OwnerLattice.create(DRIVES_MAP_LATTICE);

	/** NodeServer hosting the DLFS lattice with persistence and networking */
	private NodeServer<AHashMap<ACell, SignedData<AHashMap<AString, AVector<ACell>>>>> nodeServer;

	/** Owner whose drives are shown, or null for every owner's */
	private Identity owner;

	/** The owner's key, or null while the drives shown are read-only */
	private AKeyPair signer;

	/** The drives shown: the owner's, or every owner's while none is picked */
	private DLFSDrives shown;

	/** Whether other programs can change the owner's drives through the WebDAV server, as the user allowed */
	private boolean programsMayWrite;

	/** What the file panel shows when there is no drive: nothing, and nowhere to put anything */
	private final DLFileSystem noDrive = DLFSDrive.create().snapshot().fileSystem();

	/** WebDAV server, serving the drives shown */
	private DLFSServer webdavServer;

	/** Currently selected drive name */
	private String currentDriveName;

	/** Path to current store file */
	private File storeFile;

	/** Current Etch store (owned by this browser — must be closed on shutdown) */
	private EtchStore etchStore;

	/** Shutdown, run once: when the browser closes, or at JVM shutdown if that comes first */
	private final Shutdown.Once shutdownTask = Shutdown.once(this::shutdown);

	// UI
	private final JMenuBar menuBar = new JMenuBar();
	private final IdentityPicker ownerPicker;
	private final JLabel ownerHint = new JLabel();
	private final ActionButton unlockButton;
	private final JButton newDriveButton;
	private final JButton deleteDriveButton;
	private final JList<String> driveList;
	private final DefaultListModel<String> driveListModel;
	private DLFSPanel panel;
	private JTextField webdavField;
	private final JCheckBox programsMayWriteBox;
	private JTextField uncField;
	private JTextField storeField;

	/**
	 * Opens the user's default store, with no owner picked. Call on the EDT.
	 * @param addressBook The user's address book, which names owners
	 */
	public DLFSBrowser(UserAddressBook addressBook) {
		this(FileUtils.getFile(DEFAULT_STORE_PATH), addressBook);
	}

	/**
	 * Opens a store, creating it if absent, with no owner picked. Call on the EDT.
	 * @param storeFile Etch file holding the drives
	 * @param addressBook The user's address book, which names owners
	 */
	public DLFSBrowser(File storeFile, UserAddressBook addressBook) {
		super("DLFS Browser");
		// Saves at JVM shutdown too (Ctrl+C, logging off), before Etch files close
		Shutdown.addHook(Shutdown.SERVICE, shutdownTask);
		own(() -> {
			Shutdown.removeHook(Shutdown.SERVICE, shutdownTask);
			shutdownTask.run();
		});

		// Launch NodeServer with Etch store
		try {
			openStore(storeFile);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}

		// Start WebDAV, serving the drives just opened
		startWebDAV();

		// Layout
		setLayout(new MigLayout("fill, insets 0", "[grow]", "[][grow][]"));

		// -- Whose drives --
		ownerPicker = new IdentityPicker(KeyRing.get(), addressBook, OWNERS, ClaimedNames.NONE, this::setOwner);
		unlockButton = ActionButton.build("Unlock...", 0xe897, e -> unlockOwner(), "Unlock the owner's key to change their drives");
		JPanel ownerBar = new JPanel(new MigLayout("insets 4, hidemode 3", "[][][][][grow]"));
		ownerBar.add(new JLabel("Owner:"));
		ownerBar.add(ownerPicker, "wmin 0");
		ownerBar.add(NewKey.button("DLFS drive owner", key -> setOwner(Identity.forKey(key.getPublicKey()))));
		ownerBar.add(unlockButton);
		ownerBar.add(ownerHint, "wmin 0");
		add(ownerBar, "growx, wrap");

		// -- Create file browser content (manages tree, file list, preview) --
		panel = new DLFSPanel(noDrive, null);

		// -- Drives column --
		driveListModel = new DefaultListModel<>();
		driveList = new JList<>(driveListModel);
		driveList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
		driveList.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
		driveList.addListSelectionListener(e -> {
			if (e.getValueIsAdjusting()) return;
			String sel = driveList.getSelectedValue();
			if (sel != null && !sel.equals(currentDriveName)) {
				switchDrive(sel);
			}
		});
		// Other programs may create, rename and delete drives through WebDAV
		Refresh.whileShowing(driveList, 1000, () -> EventQueue.invokeLater(this::refreshDrives));

		JPanel driveButtons = new JPanel(new MigLayout("insets 2", "[][]"));
		newDriveButton = new JButton(SymbolIcon.get(0xe2cc, Toolkit.SMALL_ICON_SIZE));
		newDriveButton.setToolTipText("New Drive");
		newDriveButton.addActionListener(e -> promptNewDrive());
		driveButtons.add(newDriveButton);
		deleteDriveButton = new JButton(SymbolIcon.get(0xe872, Toolkit.SMALL_ICON_SIZE));
		deleteDriveButton.setToolTipText("Delete Drive");
		deleteDriveButton.addActionListener(e -> promptDeleteDrive());
		driveButtons.add(deleteDriveButton);

		// -- All 4 columns as titled panels --
		JPanel drivesCol = titledColumn("Drives", new JScrollPane(driveList), driveButtons);
		JPanel treeCol = titledColumn("Directory Tree", panel.treeScrollPane, panel.treeButtons);
		JPanel filesCol = titledColumn("Files", panel.filesScrollPane, panel.filesButtons);
		JPanel viewerCol = titledColumn("Viewer", panel.viewerScrollPane, panel.viewerButtons);

		// -- Chain of JSplitPanes: drives | tree | files | viewer --
		JSplitPane innerSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, filesCol, viewerCol);
		innerSplit.setResizeWeight(0.4);
		JSplitPane midSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, treeCol, innerSplit);
		midSplit.setResizeWeight(0.35);
		JSplitPane outerSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, drivesCol, midSplit);
		outerSplit.setDividerLocation(120);
		outerSplit.setResizeWeight(0.0);
		add(outerSplit, "grow, wrap");

		// -- Status bar --
		JPanel statusBar = new JPanel(new MigLayout("insets 4", "[][grow][][grow][][grow][]"));
		statusBar.add(new JLabel("Store:"));
		storeField = new JTextField();
		storeField.setEditable(false);
		storeField.setFont(Toolkit.MONO_FONT);
		statusBar.add(storeField, "growx");
		statusBar.add(new JLabel("WebDAV:"));
		webdavField = new JTextField();
		webdavField.setEditable(false);
		webdavField.setFont(Toolkit.MONO_FONT);
		statusBar.add(webdavField, "growx");
		statusBar.add(new JLabel("UNC Path:"));
		uncField = new JTextField();
		uncField.setEditable(false);
		uncField.setFont(Toolkit.MONO_FONT);
		statusBar.add(uncField, "growx");
		JButton exploreBtn = new JButton(SymbolIcon.get(0xe89e, Toolkit.SMALL_ICON_SIZE));
		exploreBtn.setToolTipText("Open in file explorer");
		exploreBtn.addActionListener(e -> openInExplorer());
		statusBar.add(exploreBtn, "wrap");
		programsMayWriteBox = new JCheckBox("Let other programs on this computer change these drives, signed with the owner's key");
		programsMayWriteBox.addActionListener(e -> setProgramsMayWrite(programsMayWriteBox.isSelected()));
		statusBar.add(programsMayWriteBox, "skip 2, spanx, wmin 0");
		add(statusBar, "growx");
		showDrives();

		// -- Menus --
		JMenu fileMenu = new JMenu("File");
		fileMenu.add(Toolkit.makeMenu("Change Store...", this::promptChangeStore));
		fileMenu.addSeparator();
		fileMenu.add(Toolkit.makeMenu("Explore Node...", () -> {
			panel.exploreSelectedNode();
			panel.refreshView();
		}));
		fileMenu.add(Toolkit.makeMenu("New Folder...", () -> panel.promptNewFolder()));
		fileMenu.add(Toolkit.makeMenu("Delete...", () -> panel.promptDeleteFile()));
		menuBar.add(fileMenu);

		JMenu driveMenu = new JMenu("Drive");
		driveMenu.add(Toolkit.makeMenu("New Drive...", this::promptNewDrive));
		driveMenu.add(Toolkit.makeMenu("Delete Drive", this::promptDeleteDrive));
		menuBar.add(driveMenu);
	}

	// ========== NodeServer / Store ==========

	/**
	 * Opens an Etch store, launches a NodeServer for the DLFS lattice and opens the
	 * drives to show. Creates no drive. On failure, closes whatever it opened.
	 */
	private void openStore(File file) throws IOException {
		this.storeFile = file;
		try {
			etchStore = EtchStore.create(FileUtils.ensureFilePath(file));
		} catch (java.nio.channels.OverlappingFileLockException e) {
			log.warn("Store is already locked: {}", file);
			int choice = JOptionPane.showOptionDialog(this,
				"Store file is already in use:\n" + file.getAbsolutePath()
					+ "\n\nAnother DLFS browser may be open. Use a temporary store instead?",
				"Store Locked",
				JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
				null, new String[]{"Use Temp Store", "Cancel"}, "Use Temp Store");
			if (choice == 0) {
				etchStore = EtchStore.createTemp("dlfs-temp");
				this.storeFile = new File(etchStore.getFileName());
				log.info("Using temporary store: {}", storeFile);
			} else {
				throw new IOException("Store is locked: " + file);
			}
		}

		try {
			// Local-only mode (port -1): persistence + cursor, no Netty network server
			NodeConfig localConfig = NodeConfig.create(Maps.of(NodeConfig.PORT, CVMLong.create(-1)));

			// The relay host's live application verifies owners and signs nothing;
			// the node replicates; the host's timers save, and its close saves the rest.
			nodeServer = new NodeServer<>(RelayHost.open(OWNER_LATTICE, etchStore), localConfig);
			nodeServer.launch();
			// Drives write straight into the host root, so there is no application sync
			var host = nodeServer.getHost();
			host.autoSync(Duration.ofSeconds(1)).failure()
				.thenAcceptAsync(error -> log.warn("DLFS store sync failed", error));
			host.autoFlush(Duration.ofSeconds(30)).failure()
				.thenAcceptAsync(error -> log.warn("DLFS store flush failed", error));

			openDrives();
			log.info("Opened {} drives from store: {}", listDrives().size(), file);
		} catch (Exception e) {
			closeNodeServer();
			throw new IOException("Failed to open DLFS store: " + file, e);
		}
	}

	/** Every owner's drives in the store, live. Read-only, with nothing to sign with. */
	private DLFSRegion readOnlyRegion() {
		return DLFSRegion.connect(nodeServer.getCursor().readOnly(), null);
	}

	/** The owner's drives, live, or every owner's if none is picked. Read-only, with nothing to sign with. */
	private DLFSDrives readOnlyDrives() {
		return (owner == null) ? everyOwnersDrives() : readOnlyRegion().drives(DID.keyFromDID(owner.did()));
	}

	/**
	 * Owners whose drives in the store are signed by their key, by the rule the region
	 * applies to a delivery. A store may hold other entries, such as unsigned drives
	 * from before drives had owners, which are left as they are.
	 */
	@SuppressWarnings("unchecked")
	private static List<ACell> signedOwners(DLFSRegion region) {
		List<ACell> owners = new ArrayList<>();
		AHashMap<?, ?> slots = region.value(); // untyped, as an entry may be anything
		for (ACell owner : slots.keySet()) {
			ACell slot = slots.get(owner);
			var rule = region.signingFor(owner);
			if (rule != null && slot instanceof SignedData<?> signed
				&& rule.checkForeign((SignedData<AHashMap<AString, AVector<ACell>>>) signed)) owners.add(owner);
		}
		return owners;
	}

	/**
	 * Every owner's drives, each named with its owner, as they are now. They stay
	 * current, as nothing changes a drive while no owner is picked.
	 */
	private DLFSDrives everyOwnersDrives() {
		DLFSRegion region = readOnlyRegion();
		AHashMap<AString, AVector<ACell>> all = Maps.empty();
		for (ACell each : signedOwners(region)) {
			String label = Names.shortIdentifier(DID.forKey(LatticeContext.ownerAccountKey(each)));
			DLFSDrives owned = region.drives(each);
			for (String name : owned.driveNames()) {
				all = all.assoc(Strings.create(name + " (" + label + ")"), owned.value().get(Strings.create(name)));
			}
		}
		return DLFSDrives.wrap(Cursors.root(all).readOnly());
	}

	/** Opens the drives to show. Any use of the owner's key by other programs ends with those shown before. */
	private void openDrives() {
		programsMayWrite = false;
		shown = (signer == null) ? readOnlyDrives()
			: DLFSRegion.connect(nodeServer.getCursor(), null).drives(DID.keyFromDID(owner.did()), signer::signData);
	}

	/**
	 * Shows the drives of an owner. They can be changed if the owner's key is unlocked,
	 * and are otherwise read-only until the user unlocks it. Call on the EDT.
	 * @param newOwner Identity of one of the user's keys, or null for every owner's drives, read-only
	 */
	public void setOwner(Identity newOwner) {
		boolean unlocked = (newOwner != null) && (newOwner.status(KeyRing.get(), OWNERS) == Status.CAN_SIGN);
		setOwner(newOwner, unlocked ? KeyAccess.signerFor(this, newOwner, OWNERS).keyPair() : null);
	}

	/** Lets the user change the drives shown, by unlocking their owner's key for this browser. */
	private void unlockOwner() {
		var unlocked = KeyAccess.signerFor(this, owner, OWNERS);
		if (unlocked.keyPair() == null) Toast.display(this, unlocked.reason(), Toast.FAIL);
		else setOwner(owner, unlocked.keyPair());
	}

	private void setOwner(Identity newOwner, AKeyPair newSigner) {
		owner = newOwner;
		signer = newSigner;
		openDrives();
		serveDrives();
		showDrives();
	}

	/**
	 * @return true if the user can change the drives shown
	 */
	public boolean isEditable() {
		return (signer != null) && (nodeServer != null);
	}

	/** Shows the drives now open, with the first one's files, and what the user can do with them. */
	private void showDrives() {
		ownerPicker.select((owner == null) ? null : owner.did());
		unlockButton.setVisible((owner != null) && !isEditable());
		ownerHint.setText((owner == null) ? "Pick an owner to change drives. Every owner's are shown, read-only."
			: isEditable() ? "" : "Read-only until you unlock the owner's key.");
		newDriveButton.setEnabled(isEditable());
		deleteDriveButton.setEnabled(isEditable());

		currentDriveName = null;
		refreshDrives();
		updateStatusBar();
	}

	/**
	 * Switches to another store. WebDAV stops before the store it serves closes,
	 * and the current host saves as it closes. If the new store cannot be opened,
	 * the previous one is reopened and the failure is thrown for the caller to report.
	 */
	void switchStore(File newFile) throws IOException {
		File previous = storeFile;
		stopWebDAV();
		closeNodeServer();

		IOException failure = null;
		try {
			openStore(newFile);
		} catch (IOException e) {
			failure = e;
			try {
				openStore(previous);
			} catch (IOException restore) {
				failure.addSuppressed(restore);
			}
		}

		// Restart WebDAV with the drives now open
		startWebDAV();

		showDrives();
		if (failure != null) throw failure;
	}

	/**
	 * Closes the node, then the host, which saves, then the store, the reverse of
	 * opening. The node has no peers to send a final checkpoint to. Drives close with
	 * them.
	 */
	private void closeNodeServer() {
		var node = nodeServer;
		EtchStore store = etchStore;
		nodeServer = null;
		etchStore = null;
		// Any failure closing the node still leaves the host to save and the store to close
		Cleanup cleanup = new Cleanup();
		if (node != null) {
			cleanup.run(() -> {
				try {
					node.close();
				} catch (IOException e) {
					log.warn("Error closing NodeServer: {}", e.getMessage());
				}
			});
			cleanup.run(() -> {
				try {
					node.getHost().close();
				} catch (IOException e) {
					log.warn("Error saving DLFS store: {}", e.getMessage());
				}
			});
		}
		shown = DLFSDrives.create().snapshot();
		if (store != null) cleanup.run(store::close);
		cleanup.finish();
	}

	private void stopWebDAV() {
		if (webdavServer != null) {
			webdavServer.close();
			webdavServer = null;
		}
	}

	// ========== Drive Management ==========

	/**
	 * Creates a new drive among the owner's drives.
	 * @param name Drive name
	 * @return true if created, false if it already exists, the name is not a valid drive name,
	 *         or the drives are read-only
	 */
	public boolean createDrive(String name) {
		return isEditable() && (shown.createDrive(name) != null);
	}

	/**
	 * Gets an existing drive by name.
	 */
	public DLFileSystem getDrive(String name) {
		DLFSDrive drive = shown.drive(name);
		return (drive == null) ? null : drive.fileSystem();
	}

	/**
	 * Gets the currently displayed drive.
	 */
	public DLFileSystem getCurrentDrive() {
		if (currentDriveName == null) return null;
		return getDrive(currentDriveName);
	}

	/**
	 * Lists all drive names.
	 */
	public List<String> listDrives() {
		return shown.driveNames().stream().filter(DLFSDriveManager::isValidDriveName).toList();
	}

	/**
	 * Deletes one of the owner's drives.
	 * @param name Drive name
	 * @return true if deleted, false if there is no such drive or the drives are read-only
	 */
	public boolean deleteDrive(String name) {
		return isEditable() && shown.deleteDrive(name);
	}

	// ========== UI Actions ==========

	private void switchDrive(String name) {
		DLFileSystem drive = getDrive(name);
		if (drive == null) return;
		currentDriveName = name;
		panel.setDrive(drive, name);
	}

	/** Whether the drives can be changed, telling the user why not. */
	private boolean checkEditable() {
		if (isEditable()) return true;
		Toast.display(this, ownerHint.getText(), Toast.FAIL);
		return false;
	}

	/** Whether no owner has a drive in the store. */
	private boolean isStoreEmpty() {
		DLFSRegion region = readOnlyRegion();
		for (ACell each : signedOwners(region)) {
			if (!region.drives(each).driveNames().isEmpty()) return false;
		}
		return true;
	}

	private void promptNewDrive() {
		if (!checkEditable()) return;
		JTextField nameField = new JTextField(20);
		JCheckBox examples = new JCheckBox("Start with example folders", true);
		JPanel prompt = new JPanel(new MigLayout("insets 0, wrap 1", "[grow, fill]"));
		prompt.add(new JLabel("Drive name:"));
		prompt.add(nameField);
		boolean first = isStoreEmpty();
		if (first) {
			nameField.setText("demo");
			prompt.add(examples);
		}
		if (JOptionPane.showConfirmDialog(this, prompt, "New Drive", JOptionPane.OK_CANCEL_OPTION,
			JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
		String name = nameField.getText().trim();
		if (name.isEmpty()) return;
		if (!createDrive(name)) {
			JOptionPane.showMessageDialog(this, "Drive '" + name + "' already exists or is not a valid drive name.", "Error", JOptionPane.ERROR_MESSAGE);
			return;
		}
		if (first && examples.isSelected()) populateDemoDrive(getDrive(name));
		currentDriveName = name;
		refreshDrives();
	}

	private void promptDeleteDrive() {
		if (!checkEditable() || currentDriveName == null) return;
		int confirm = JOptionPane.showConfirmDialog(this,
			"Delete drive '" + currentDriveName + "'?", "Confirm Delete",
			JOptionPane.YES_NO_OPTION);
		if (confirm != JOptionPane.YES_OPTION) return;

		deleteDrive(currentDriveName);
		refreshDrives();
	}

	private void promptChangeStore() {
		JFileChooser chooser = new JFileChooser();
		chooser.setDialogTitle("Select DLFS Store");
		chooser.setFileFilter(new FileNameExtensionFilter("Etch database (*.db)", "db"));
		if (storeFile != null) {
			chooser.setCurrentDirectory(storeFile.getParentFile());
			chooser.setSelectedFile(storeFile);
		}

		JCheckBox createNew = new JCheckBox("Create new store if file doesn't exist", true);
		chooser.setAccessory(createNew);

		int result = chooser.showOpenDialog(this);
		if (result != JFileChooser.APPROVE_OPTION) return;

		File selected = chooser.getSelectedFile();
		if (!selected.exists() && !createNew.isSelected()) {
			JOptionPane.showMessageDialog(this,
				"File does not exist and 'Create new' is unchecked.",
				"Error", JOptionPane.ERROR_MESSAGE);
			return;
		}

		try {
			switchStore(selected);
		} catch (IOException e) {
			log.warn("Failed to open DLFS store: {}", selected, e);
			JOptionPane.showMessageDialog(this,
				"Could not open store:\n" + selected.getAbsolutePath() + "\n\n" + e.getMessage(),
				"Error", JOptionPane.ERROR_MESSAGE);
		}
	}

	/** Shows the drives there are now, with the files of the current one, or of the first if it has gone. */
	private void refreshDrives() {
		List<String> names = listDrives();
		if (!names.contains(currentDriveName)) currentDriveName = names.isEmpty() ? null : names.get(0);
		if (!names.equals(Collections.list(driveListModel.elements()))) {
			driveListModel.clear();
			driveListModel.addAll(names);
		}
		if (!Objects.equals(currentDriveName, driveList.getSelectedValue())) {
			driveList.setSelectedValue(currentDriveName, true); // scrolls to it, so only on a change
		}

		DLFileSystem drive = getCurrentDrive();
		if (drive == null) drive = noDrive;
		if (drive != panel.getFileSystem()) panel.setDrive(drive, currentDriveName);
	}

	// ========== WebDAV ==========

	private void startWebDAV() {
		try {
			webdavServer = DLFSServer.create(DLFSDriveManager.createRouter());
			serveDrives();
			webdavServer.start(0);
			log.info("WebDAV server started on port {}", webdavServer.getPort());
		} catch (Exception e) {
			log.warn("Failed to start WebDAV server: {}", e.getMessage());
			webdavServer = null;
		}
	}

	/**
	 * Serves the drives shown over WebDAV, in place of any served before. Unless the
	 * user allowed changes, what is served has no way to sign one.
	 */
	private void serveDrives() {
		if (webdavServer == null) return;
		boolean asShown = programsMayWrite || !isEditable();
		webdavServer.getDriveManager().remount(null, asShown ? shown : readOnlyDrives());
	}

	/**
	 * Lets other programs on this computer change the drives shown, signed with the
	 * owner's key, or stops them. Covers all that the WebDAV server offers, its MCP
	 * tools included. Allowed only while the user can change the drives, and ends when
	 * the owner or the store changes. Call on the EDT.
	 * @param allow true to let other programs change the drives
	 */
	void setProgramsMayWrite(boolean allow) {
		programsMayWrite = allow && isEditable();
		serveDrives();
		updateStatusBar();
	}

	String getWebDAVUrl() {
		if (webdavServer == null) return null;
		return "http://localhost:" + webdavServer.getPort() + "/dlfs/";
	}

	private void updateStatusBar() {
		storeField.setText(storeFile != null ? storeFile.getAbsolutePath() : "None");
		String url = getWebDAVUrl();
		webdavField.setText(url != null ? url : "Not available");
		programsMayWriteBox.setSelected(programsMayWrite);
		programsMayWriteBox.setEnabled(url != null && isEditable());
		String unc = getUNCPath();
		uncField.setText(unc != null ? unc : "Not available");
	}

	String getUNCPath() {
		if (webdavServer == null) return null;
		int port = webdavServer.getPort();
		if (port == 80) {
			return "\\\\localhost\\dlfs\\";
		}
		return "\\\\localhost@" + port + "\\dlfs\\";
	}

	private void openInExplorer() {
		String url = getWebDAVUrl();
		if (url == null) return;
		try {
			String os = System.getProperty("os.name", "").toLowerCase();
			if (os.contains("win")) {
				Runtime.getRuntime().exec(new String[]{"explorer.exe", getUNCPath()});
			} else if (os.contains("mac")) {
				Runtime.getRuntime().exec(new String[]{"open", url});
			} else {
				Runtime.getRuntime().exec(new String[]{"xdg-open", url});
			}
		} catch (IOException ex) {
			log.warn("Failed to open file explorer: {}", ex.getMessage());
		}
	}

	// ========== Layout helpers ==========

	/**
	 * Creates a column panel with consistent layout: title, content, optional buttons.
	 * Uses MigLayout with min width 0 so split pane dividers move freely.
	 */
	static JPanel titledColumn(String title, javax.swing.JComponent content, JPanel buttons) {
		String rows = (buttons != null) ? "[][grow][]" : "[][grow]";
		JPanel p = new JPanel(new MigLayout("fill, insets 0", "[grow,fill,0:0:]", rows));
		JLabel header = new JLabel(title);
		header.setBorder(BorderFactory.createEmptyBorder(2, 4, 2, 4));
		p.add(header, "growx, wrap");
		p.add(content, "grow, wmin 0, wrap");
		if (buttons != null) p.add(buttons, "growx");
		return p;
	}

	// ========== Demo Data ==========

	static void populateDemoDrive(DLFileSystem drive) {
		if (drive == null) return;
		DLPath p = drive.getRoot();
		try {
			Files.createDirectory(p.resolve("training"));
			Files.createDirectory(p.resolve("models"));
			Files.createDirectory(p.resolve("input"));
			Files.createDirectory(p.resolve("provenance"));
			Files.createDirectory(p.resolve("pytools"));
			Files.createDirectory(p.resolve("cuda"));
			Files.createFile(p.resolve("models/ace1.tensor"));
			Files.createFile(p.resolve("models/ace2.tensor"));
			Files.createDirectories(p.resolve("models/old"));
			Files.createDirectories(p.resolve("models/experimental"));
			Files.createFile(p.resolve("tombstone"));
			Files.delete(p.resolve("tombstone"));
		} catch (Exception e) {
			log.warn("Error populating demo drive", e);
		}
	}

	/**
	 * Static factory for a standalone demo drive (backwards compatibility).
	 */
	public static DLFileSystem createDemoDrive() {
		DLFileSystem drive = DLFS.createLocal();
		DLPath p = drive.getRoot();
		try {
			Files.createDirectory(p.resolve("training"));
			Files.createDirectory(p.resolve("models"));
			Files.createDirectory(p.resolve("input"));
			Files.createDirectory(p.resolve("provenance"));
			Files.createDirectory(p.resolve("pytools"));
			Files.createDirectory(p.resolve("cuda"));
			Files.createFile(p.resolve("models/ace1.tensor"));
			Files.createFile(p.resolve("models/ace2.tensor"));
			Files.createDirectories(p.resolve("models/old"));
			Files.createDirectories(p.resolve("models/experimental"));
			Files.createFile(p.resolve("tombstone"));
			Files.delete(p.resolve("tombstone"));
		} catch (Exception e) {
			e.printStackTrace();
		}
		return drive;
	}

	// ========== Lifecycle ==========

	@Override
	public void afterRun() {
		JFrame frame=getFrame();
		if (frame!=null) frame.setJMenuBar(menuBar); // null if closed before shown
		super.afterRun();
	}

	/** Stops the browser, WebDAV and the NodeServer, saving state. Runs once, as {@link #shutdownTask}. */
	private void shutdown() {
		Cleanup cleanup = new Cleanup();
		if (panel != null) cleanup.run(panel::close);
		cleanup.run(this::stopWebDAV);
		cleanup.run(this::closeNodeServer);
		cleanup.finish();
	}

	public static void main(String[] args) {
		Toolkit.init();
		DLFSBrowser gui = CompletableFuture.supplyAsync(() -> new DLFSBrowser(new UserAddressBook()), Async.EDT).join();
		gui.run();
		gui.waitForClose();
		System.exit(0);
	}
}
