package convex.lattice.fs;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.WatchEvent.Kind;
import java.nio.file.WatchEvent.Modifier;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Pattern;

import convex.core.data.AString;
import convex.core.data.StringShort;
import convex.core.util.Utils;

/**
 * A DLFS Path implementation of java.nio.file.Path
 * 
 * Path components are Strings, separated by "/"
 */
public final class DLPath implements Path {

	// A component and its optional NIO adapter share the same logical names.
	// Derived paths keep this binding without opening an adapter.
	interface Mount {
		DLFileSystem fileSystem();
	}

	private final Mount mount;
	protected final AString[] names;
	protected final boolean absolute;
	protected final int count;
	
	private String pathString=null;
	// Paths are immutable. Cache only their normalised names within the mount,
	// never a resolved entry (which would pin an old version of the drive).
	private DLPath absoluteNormal;
	
	static final StringShort DOT=StringShort.create(".");
	static final StringShort SLASHDOT=StringShort.create("/.");
	static final StringShort DOTDOT=StringShort.create("..");
	
	static final AString[] EMPTY_STRINGS = new AString[0];

	DLPath(Mount fs) {
		this(fs,EMPTY_STRINGS,false);
	}
	
	DLPath(Mount fs,AString[] names, boolean absolute) {
		this.mount=fs;
		this.names=names;
		this.absolute=absolute;
		this.count=names.length;
	}

	static final Pattern endSlashes = Pattern.compile("/+$");
	
	static DLPath create(Mount fs, String fullPath) {
		String path=fullPath;
		String sep=DLFileSystem.SEP;
		if (path.isEmpty()) throw new InvalidPathException(fullPath,"Empty path name");
		
		boolean absolute=false;
		{
			int ix=0;
			while ((ix<path.length())&&(path.charAt(ix)=='/')) {
				ix++;
			}
			if (ix>0) {
				absolute=true;
				path=path.substring(ix);
			}
		}
		
		// From POSIX 4.11 A pathname that contains at least one non-slash character and that ends with one or more trailing slashes shall be resolved as if a single dot character ( '.' ) were appended to the pathname.
		if (path.endsWith(sep)) {
			path=endSlashes.matcher(path).replaceAll("/.");
		}

		String[] names=path.isEmpty()?Utils.EMPTY_STRINGS:path.split(sep);
		int n=names.length;
		AString[] ns=new AString[n];
		boolean normal=absolute;
		for (int i=0; i<n; i++) {
			String name=names[i];
			if (name.equals(".") || name.equals("..")) normal=false;
			AString cname=DLFS.checkName(name);
			if (cname==null) throw new InvalidPathException(fullPath,"Invalid path name at position "+i);
			ns[i]=cname;
		}
		DLPath result=new DLPath(fs,ns,absolute);
		if (normal) result.absoluteNormal=result;
		return result;
	}
	
	@Override
	public DLFileSystem getFileSystem() {
		return mount.fileSystem();
	}

	boolean sameMount(DLPath other) {
		if (mount==other.mount) return true;
		if (mount instanceof ADLFSDrive<?> drive) return drive.mountedFileSystem()==other.mount;
		return other.mount instanceof ADLFSDrive<?> drive && drive.mountedFileSystem()==mount;
	}

	private DLPath emptyPath() {
		return mount instanceof DLFileSystem fs?fs.getEmptyPath():new DLPath(mount);
	}

	@Override
	public boolean isAbsolute() {
		return absolute;
	}

	@Override
	public DLPath getRoot() {
		if (!absolute) return null; 
		return mount instanceof ADLFSDrive<?> drive?drive.path():getFileSystem().getRoot();
	}

	@Override
	public DLPath getFileName() {
		if (count==0) return null;
		if (!absolute&(count==1)) return this;
		return new DLPath(mount,new AString[] {names[count-1]},false);
	}

	@Override
	public DLPath getParent() {
		int n=getNameCount();
		if (n==0) return null;
		return new DLPath(mount,Arrays.copyOf(names, n-1),absolute);
	}

	@Override
	public int getNameCount() {
		return count;
	}

	@Override
	public DLPath getName(int index) {
		int n=getNameCount();
		if ((index<0)||(index>=n)) throw new IllegalArgumentException("index out of range");
		if (!absolute&(count==1)) return this;
		return new DLPath(mount,new AString[] {names[index]},false);
	}

	@Override
	public DLPath subpath(int beginIndex, int endIndex) {
		int n=getNameCount();
		if ((beginIndex<0)||(endIndex>n)) throw new IllegalArgumentException("index out of range");
		if (beginIndex>endIndex) throw new IllegalArgumentException("negative length");
		if (beginIndex==endIndex) return emptyPath();
		if (!absolute&&(beginIndex==0)&&(endIndex==n)) return this;
		return new DLPath(mount,Arrays.copyOfRange(names, beginIndex, endIndex),false);
	}
	
	/**
	 * Return a subpath starting from the given index
	 * @param beginIndex Starting index
	 * @return Relative subpath in smae manner as {@link #subpath(int, int)}
	 */
	public DLPath subpath(int beginIndex) {
		return subpath(beginIndex,count);
	}

	// Path's default String overloads ask the filesystem to parse the name.
	// Use the same parser directly so logical navigation needs no adapter.
	@Override public boolean startsWith(String other) { return startsWith(create(mount,other)); }
	@Override public boolean endsWith(String other) { return endsWith(create(mount,other)); }

	@Override
	public boolean startsWith(Path other) {
		if (!(other instanceof DLPath)) return false;
		return startsWith((DLPath)other);
	}
	
	public boolean startsWith(DLPath other) {
		if (absolute!=other.absolute) return false;
		int n=other.getNameCount();
		if (n>count) return false; // can't start with a longer path!
		if (!sameMount(other)) return false;
		return Utils.arrayEquals(names,other.names,n);
	}

	@Override
	public boolean endsWith(Path other) {
		if (other instanceof DLPath dlp) {
			return endsWith(dlp);
		}
		return false;
	}
	
	public boolean endsWith(DLPath other) {
		// A rooted suffix must include the whole path. Compare relative
		// suffixes in place, without constructing a subpath.
		if (other.absolute || other.count==0) return equals(other);
		int offset=count-other.count;
		return offset>=0 && sameMount(other) && Arrays.equals(names,offset,count,other.names,0,other.count);
	}

	@Override
	public DLPath normalize() {
		if (count==0) return this;  // nothing to normalize
		
		int j=0; // new names
		AString[] dest=names;
		for (int i=0; i<count; i++) {
			AString c=names[i];
			int strategy; // -1 = delete previous, 0 = skip, 1 = keep 
			if (DOT.equals(c)) {
				// skip over this (don't increment j)
				strategy=0;
			} else if (DOTDOT.equals(c)){
				if (absolute) {
					// we always back up in absolute paths, delete previous iff it exists
					strategy=(j>0)?-1:0; 
				} else {
					// we delete previous if it wasn't .. itself, otherwise keep
					strategy=((j>0)&&(!DOTDOT.equals(dest[j-1])))?-1:1;
				}
			} else {
				// copy element across iff we have dest, increment j always
				strategy=1;
			}
			switch (strategy) {
				case -1: if (dest==names) dest=names.clone(); if (j>0) j--; break;
				case 0: if (dest==names) dest=names.clone(); break; // skip by not incrementing j
				case 1: if (dest!=names) dest[j]=c; j++; break; // copy across
			}
		}
		if (j==count) return this; // nothing changed
		if (dest.length>j) dest=Arrays.copyOfRange(dest,0,j); // trim to length j if needed
		return new DLPath(mount,dest,absolute);
	}

	@Override
	public DLPath resolve(String other) {
		return (DLPath)resolve(create(mount,other));
	}

	@Override
	public Path resolve(Path other) {
		if (other.isAbsolute()) return other;
		if (other.getNameCount()==0) return this;
		AString[] newNames=Utils.concat(names, extractNames(other));
		return new DLPath(mount,newNames,absolute);
	}
	
	public DLPath resolve(AString nameToAppend) {
		AString name=DLFS.checkName(nameToAppend);
		if (name==null) throw new InvalidPathException(nameToAppend.toString(),"Invalid path name: ");
		AString[] newNames=Arrays.copyOf(names, count+1);
		newNames[count]=name;
		return new DLPath(mount,newNames,absolute);
	}

	/** Append literal component names in one copy. Never keep a caller's request array. */
	DLPath appendNames(AString[] request,int start,int end) {
		AString[] result=Arrays.copyOf(names,count+end-start);
		for (int i=start;i<end;i++) {
			DLFSEntry.requireName(request,i,end);
			result[count+i-start]=request[i];
		}
		return new DLPath(mount,result,absolute);
	}

	/**
	 * Get CVM names from another path as an array
	 * @param other Other path (should be a {@link DLPath})
	 * @return CVM name array
	 */
	private static AString[] extractNames(Path other) {
		if (other instanceof DLPath) {
			return ((DLPath)other).names;
		}
		return null;
	}

	@Override
	public DLPath relativize(Path other) {
		if (!(other instanceof DLPath)) throw new IllegalArgumentException("Not a DLFS path");
		return relativize((DLPath) other);
	}
	
	public DLPath relativize(DLPath other) {
		// same path implies relative path is the empty path
		if (this.equals(other)) return emptyPath();
		
		// if only one is absolute, can't construct relative path
		if (absolute!=other.isAbsolute()) return null;
		
		// can't produce relative path backwards
		int extra = other.count-count;
		if (extra<0) return null;
		
		for (int i=0; i<count; i++) {
			if (!Objects.equals(names[i], other.names[i])) return null;
		}
		
		AString[] newNames=Arrays.copyOfRange(other.names, count, count+extra);
		return new DLPath(mount,newNames,false);
	}

	@Override
	public URI toUri() {
		try {
			return new URI(getFileSystem().provider.getScheme(),toString(),null);
		} catch (URISyntaxException e) {
			throw new Error("Invalid URI construction?",e);
		}
	}

	@Override
	public DLPath toAbsolutePath() {
		if (absolute) return this;
		return new DLPath(mount,names,true);
	}

	/** Absolute, normalised lookup path. A repeated lookup needs no segment scan. */
	DLPath absoluteNormal() {
		DLPath p=absoluteNormal;
		if (p==null) {
			p=toAbsolutePath().normalize();
			p.absoluteNormal=p;
			absoluteNormal=p;
		}
		return p;
	}

	/** Reuse the immutable name array when crossing handles on the same drive. */
	DLPath on(DLFileSystem fs) {
		return mount==fs?this:new DLPath(fs,names,absolute);
	}

	@Override
	public DLPath toRealPath(LinkOption... options) throws IOException {
		if (absolute) return this;
		return toAbsolutePath();
	}

	/** Experimental. Registers this directory with the mount's DLFS watch service. */
	@Override
	public WatchKey register(WatchService watcher, Kind<?>[] events, Modifier... modifiers) throws IOException {
		Objects.requireNonNull(watcher);
		if (!(watcher instanceof DLWatchService service)) throw new java.nio.file.ProviderMismatchException();
		return service.register(this,events,modifiers);
	}

	@Override
	public int compareTo(Path other) {
		if (!(other instanceof DLPath)) throw new IllegalArgumentException("Not a data lattice path!");
		return compareTo((DLPath)other);
	}
	
	public int compareTo(DLPath other) {
		if (absolute!=other.absolute) return absolute?-1:1;
		int n1=this.getNameCount();
		int n2=other.getNameCount(); 
		int n=Math.min(n1,n2);
		for (int i=0; i<n; i++) {
			int c=names[i].compareTo(other.names[i]);
			if (c!=0) return c;
		}
		return n1-n2;
	}
	
	@Override
	public String toString() {
		if (pathString!=null) return pathString;
		
		String[] ns=getJavaNames();
		String joined=String.join("/", ns);
		if (absolute) joined="/"+joined;
		
		// special case for empty path
		if (joined.isEmpty()) joined=".";

		pathString=joined;
		return joined;
	}
	
	protected String[] getJavaNames() {
		String[] ns=new String[count];
		for (int i=0; i<count; i++) {
			ns[i]=names[i].toString();
		}
		return ns;
	}

	@Override
	public boolean equals(Object other) {
		if (!(other instanceof DLPath)) return false;
		return equals((DLPath)other);
	}
	
	@Override
	public int hashCode() {
		return toString().hashCode();
	}
	
	public boolean equals(DLPath other) {
		if (this==other) return true;
		if (other==null || absolute!=other.absolute || count!=other.count) return false;
		return sameMount(other) && Arrays.equals(names,other.names);
	}

	public AString getCVMName(int i) {
		return names[i];
	}

	public AString getCVMFileName() {
		if (count==0) return null;
		return names[count-1];
	}



}
