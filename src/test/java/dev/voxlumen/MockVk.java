package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.Destroyable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import java.nio.*;
import java.util.*;
import static org.lwjgl.vulkan.VK12.*;

/** Validates host arguments only. Synthetic sizes, handles and timestamps do not measure performance. */
public final class MockVk {
    private static long next=100;
    private static final List<Destroyable> retired=new ArrayList<>();
    private static final Set<Long> handles=new HashSet<>();
    private static final Map<Long,ByteBuffer> mapped=new HashMap<>();
    private static final Map<Long,Long> sizes=new HashMap<>();
    private static int dispatches, builds, copies, sets, calls, noiseUploads;
    private static final List<Long> programs=new ArrayList<>();
    /** Public because the mock class loader puts its caller in another runtime package. */
    public static int programCount() { return programs.size(); }
    private static int phase,queryCount,queryIndex;
    private static int inlineReflections,inlineVolumes;
    private static long bound;
    private static long expectedImageAllocation, weatherScratch;
    private static boolean computeBarrier, copyBarrier, clearReady, cleared, dropletsReady;
    private static void require(boolean condition,String message) {
        if (!condition) throw new AssertionError("Mock Vulkan: "+message);
    }
    public static void retire() { retired.forEach(Destroyable::destroy); retired.clear(); }
    public static void finish() {
        retire();
        require(handles.isEmpty() && mapped.isEmpty(),"Leaked handles or mapped buffers "+handles);
        require(dispatches==25 && builds==8 && copies==3 && sets==3 && noiseUploads==1 && cleared,"Bad frame command count");
        require(queryIndex==2 && queryCount==2,"Timing remained enabled after closing diagnostics");
        require(inlineReflections==3 && inlineVolumes==1,"Missing lighting fallback constants");
        System.out.println("  CPU mock recorder: "+calls+" calls, "+builds+" AS builds, "+dispatches+" compute dispatches, no live handles");
    }
    public static long observe(String name,Object[] a) {
        calls++;
        if (name.startsWith("vkCreate") || name.equals("vkAllocateMemory")) {
            long id=++next;
            handles.add(id);
            ((LongBuffer)a[a.length-1]).put(0,id);
            switch(name) {
                case "vkCreateBuffer" -> {
                    var b=(VkBufferCreateInfo)a[1];
                    require(b.size()>0 && (b.usage()&VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)!=0,"Buffer flags");
                    sizes.put(id,b.size());
                }
                case "vkAllocateMemory" -> {
                    var m=(VkMemoryAllocateInfo)a[1];
                    require(m.allocationSize()>0 && (m.pNext()==0 ? m.allocationSize()==expectedImageAllocation :
                            (VkMemoryAllocateFlagsInfo.create(m.pNext()).flags()&2)!=0),"Allocation type");
                    expectedImageAllocation=0;
                }
                case "vkCreateImage" -> {
                    var info=(VkImageCreateInfo)a[1];
                    if (info.imageType()==VK_IMAGE_TYPE_3D) {
                        require(info.extent().width()==64 && info.extent().height()==64 && info.extent().depth()==64
                                && info.format()==VK_FORMAT_R8G8B8A8_UNORM,"Noise volume");
                        sizes.put(id,64L*64*64*4);
                    } else {
                        require(info.imageType()==VK_IMAGE_TYPE_2D && info.extent().depth()==1
                                && info.format()==VK_FORMAT_R32_UINT && info.tiling()==VK_IMAGE_TILING_OPTIMAL
                                && info.usage()==(VK_IMAGE_USAGE_STORAGE_BIT|VK_IMAGE_USAGE_TRANSFER_SRC_BIT),"Display image");
                        sizes.put(id,4L*info.extent().width()*info.extent().height());
                    }
                }
                case "vkCreateImageView" -> {
                    var info=(VkImageViewCreateInfo)a[1];
                    require(handles.contains(info.image()) && info.viewType()==
                            (info.format()==VK_FORMAT_R32_UINT ? VK_IMAGE_VIEW_TYPE_2D : VK_IMAGE_VIEW_TYPE_3D),"Image view");
                }
                case "vkCreateAccelerationStructureKHR" -> {
                    var t=(VkAccelerationStructureCreateInfoKHR)a[1];
                    require(t.size()>0 && t.offset()%256==0 && t.offset()+t.size()<=sizes.get(t.buffer()),"AS storage");
                }
                case "vkCreateComputePipelines" -> {
                    var info=((VkComputePipelineCreateInfo.Buffer)a[2]).get(0);
                    require(info.stage().stage()==VK_SHADER_STAGE_COMPUTE_BIT && info.stage().pNameString().equals("main"),"Shader entry");
                    require(handles.contains(info.stage().module()) && handles.contains(info.layout()),"Pipeline handles");
                    programs.add(id);
                }
                case "vkCreateShaderModule" -> {
                    var m=(VkShaderModuleCreateInfo)a[1];
                    require(m.codeSize()>16 && m.pCode().getInt(0)==0x07230203,"Invalid module");
                }
                case "vkCreateDescriptorSetLayout" -> {
                    var di=(VkDescriptorSetLayoutCreateInfo)a[1];
                    require(di.bindingCount()==14 && di.pBindings().get(2).descriptorCount()==64,"Descriptor layout");
                }
                case "vkCreateDescriptorPool" -> require(((VkDescriptorPoolCreateInfo)a[1]).poolSizeCount()==5,"Descriptor pool");
                case "vkCreatePipelineLayout" -> require(((VkPipelineLayoutCreateInfo)a[1]).setLayoutCount()==1,"Pipeline layout");
                case "vkCreateQueryPool" -> require(((VkQueryPoolCreateInfo)a[1]).queryCount()==FrameStats.QUERIES,
                        "Timestamp pool size");
                case "vkCreateSampler" -> {}
                default -> throw new AssertionError(name);
            }
            return 0;
        }
        if (name.startsWith("vkDestroy") || name.equals("vkFreeMemory")) {
            require(handles.remove((Long)a[1]),"Double destroy "+name);
            sizes.remove((Long)a[1]);
            return 0;
        }
        switch(name) {
            case "queueForDestroy" -> retired.add((Destroyable)a[1]);
            case "vkGetBufferMemoryRequirements","vkGetImageMemoryRequirements" -> {
                var req=(VkMemoryRequirements)a[2];
                var bytes=MemoryUtil.memByteBuffer(req.address(),req.sizeof());
                if (name.equals("vkGetImageMemoryRequirements")) expectedImageAllocation=sizes.get((Long)a[1]);
                bytes.putLong(VkMemoryRequirements.SIZE,sizes.get((Long)a[1]));
                bytes.putLong(VkMemoryRequirements.ALIGNMENT,256);
                bytes.putInt(VkMemoryRequirements.MEMORYTYPEBITS,1);
            }
            case "vkGetBufferDeviceAddress" -> { return ((VkBufferDeviceAddressInfo)a[1]).buffer()<<26; }
            case "vkGetAccelerationStructureDeviceAddressKHR" -> {
                return ((VkAccelerationStructureDeviceAddressInfoKHR)a[1]).accelerationStructure()<<26;
            }
            case "vkMapMemory" -> {
                var buffer=MemoryUtil.memCalloc(Math.toIntExact((long)a[3]));
                mapped.put((Long)a[1],buffer);
                ((PointerBuffer)a[5]).put(0,MemoryUtil.memAddress(buffer));
            }
            case "vkUnmapMemory" -> MemoryUtil.memFree(mapped.remove((Long)a[1]));
            case "vkGetAccelerationStructureBuildSizesKHR" -> {
                var d=(VkAccelerationStructureBuildGeometryInfoKHR)a[2];
                require(d.geometryCount()>0 && d.geometryCount()==((IntBuffer)a[3]).remaining(),"Geometry size query");
                var result=(VkAccelerationStructureBuildSizesInfoKHR)a[4];
                var out=MemoryUtil.memByteBuffer(result.address(),result.sizeof());
                out.putLong(VkAccelerationStructureBuildSizesInfoKHR.ACCELERATIONSTRUCTURESIZE,1024L*d.geometryCount());
                out.putLong(VkAccelerationStructureBuildSizesInfoKHR.BUILDSCRATCHSIZE,3073);
            }
            case "vkCmdBuildAccelerationStructuresKHR" -> {
                var b=((VkAccelerationStructureBuildGeometryInfoKHR.Buffer)a[1]).get(0);
                require(b.geometryCount()>0 && handles.contains(b.dstAccelerationStructure()),"Empty AS descriptor");
                require(b.scratchData().deviceAddress()!=0 && b.scratchData().deviceAddress()%256==0,"Scratch alignment");
                require(((PointerBuffer)a[2]).get(0)!=0,"Build ranges");
                builds++;
            }
            case "vkAllocateDescriptorSets" -> {
                require(((VkDescriptorSetAllocateInfo)a[1]).descriptorSetCount()==1,"Allocate set");
                ((LongBuffer)a[2]).put(0,700);
            }
            case "vkUpdateDescriptorSets" -> {
                var writes=(VkWriteDescriptorSet.Buffer)a[1];
                require(writes.remaining()==14,"Set write count");
                for (int i=0;i<14;i++) {
                    var w=writes.get(i);
                    require(w.dstBinding()==i && w.dstSet()==700 && w.descriptorCount()==(i==2?64:1),"Descriptor count "+i);
                    if (i==0) require(handles.contains(VkWriteDescriptorSetAccelerationStructureKHR.create(w.pNext()).pAccelerationStructures().get(0)),"TLAS");
                    else if (i==2) require(w.pImageInfo().get(63).imageView()==701,"Texture array");
                    else if (i==3 || i==11) require(handles.contains(w.pImageInfo().get(0).sampler()),"Sampler");
                    else if (i==7) require(w.descriptorType()==VK_DESCRIPTOR_TYPE_STORAGE_IMAGE &&
                            handles.contains(w.pImageInfo().get(0).imageView()) &&
                            w.pImageInfo().get(0).imageLayout()==VK_IMAGE_LAYOUT_GENERAL,"Output image descriptor");
                    else if (i==10) require(handles.contains(w.pImageInfo().get(0).imageView()),"Noise texture");
                    else {
                        var bi=w.pBufferInfo().get(0);
                        require(bi.range()==sizes.get(bi.buffer()),"SSBO range");
                    }
                }
                long old=writes.get(5).pBufferInfo().get(0).buffer();
                long current=writes.get(6).pBufferInfo().get(0).buffer();
                long normals=writes.get(13).pBufferInfo().get(0).buffer();
                long samples=writes.get(4).pBufferInfo().get(0).buffer();
                int width=copies==2?641:320, height=copies==2?399:180;
                require(samples!=normals && sizes.get(samples)==sizes.get(current)+16+NativeTiles.metadataBytes(width,height),
                        "Exposure and native tile schedule outside the weather clear");
                weatherScratch=normals;
                long glareBytes=8L*Math.ceilDiv(width,8)*Math.ceilDiv(height,8);
                require(sizes.get(normals)>=(copies==2?4L*width*height:0)+glareBytes,"Lens scratch overlaps weather");
                require(old!=current && normals!=current && (copies==0)==(normals==old),"History and indirect scratch");
                sets++;
            }
            case "vkCmdCopyBuffer" -> {
                var r=((VkBufferCopy.Buffer)a[3]).get(0);
                require(r.srcOffset()+r.size()<=sizes.get((Long)a[1]) && r.dstOffset()+r.size()<=sizes.get((Long)a[2]),"Copy exceeds allocation");
            }
            case "vkCmdFillBuffer" -> {
                require(copies==2 && phase==9 && clearReady && !cleared,"Early precipitation clear");
                require((long)a[1]==weatherScratch && (long)a[2]==0 && (long)a[3]==641L*399*4 && (long)a[3]<=sizes.get((Long)a[1]) &&
                        (int)a[4]==0,"Weather buffer range");
                cleared=true;
            }
            case "vkCmdPushConstants" -> {
                if (a[4] instanceof LongBuffer capture) {
                    require((copies==1 && phase==4 || copies==2 && phase==5) &&
                            capture.remaining()==1 && capture.get(0)==0, "Unexpected AO capture outside stage debug");
                } else if (a[4] instanceof IntBuffer cloud && phase==1) {
                    require(copies>0 && cloud.remaining()==1 && cloud.get(0)==0,
                            "Cloud hemisphere must start at the world map");
                } else if (a[4] instanceof IntBuffer volume && copies==2 && phase==2) {
                    require((int)a[3]==0 && volume.remaining()==4 && volume.get(0)==0 &&
                            volume.get(1)==0 && volume.get(2)==0 && volume.get(3)==0,
                            "Unindexed volume must have no batch or light exclusion radius");
                    inlineVolumes++;
                } else if (a[4] instanceof IntBuffer reflection && phase==new int[]{0,3,4}[copies]) {
                    require((int)a[3]==0 && reflection.remaining()==4 && reflection.get(0)==0 && reflection.get(1)==0 &&
                            reflection.get(2)==0 && reflection.get(3)==0, "Unexpected reflection queue on sparse lights");
                    inlineReflections++;
                } else if (a[4] instanceof IntBuffer addresses) {
                    require(copies==2 && phase==6 && addresses.remaining()==4,"Local light constants");
                    for(int i=0;i<4;i++)require(addresses.get(i)==0,"Unexpected reservoir on eight lights");
                } else {
                    require(copies==2 && ((FloatBuffer)a[4]).get(0)<0,"New exposure history must not be read");
                }
            }
            case "vkCmdDispatch" -> {
                require((int)a[1]>0 && (int)a[2]>0 && (int)a[3]==1,"Workgroup count");
                int program=switch(copies) {
                    case 0 -> new int[]{1,4,10,11,7}[phase]; // direct only, resolve, lens effects, display
                    case 1 -> new int[]{9,0,12,1,2,4,7}[phase]; // clouds and fog without shafts
                    default -> new int[]{9,0,12,8,1,2,3,4,5,6,10,11,7}[phase]; // also run scattering, dense lighting, metering and precipitation
                };
                require(bound==programs.get(program),"Dispatch order copies="+copies+" phase="+phase+
                        " program="+program+" bound="+bound+" expected="+programs.get(program));
                require(phase==0 || program==8 || computeBarrier,"Missing inter-dispatch visibility");
                if (program==2) require(copies>0,"One bounce should skip indirect");
                if (program==7) require((int)a[1]==(copies==2?81:40) && (int)a[2]==(copies==2?50:23),"Output group size");
                if (program==5) require((int)a[1]==1 && (int)a[2]==1,"Single exposure group");
                if (program==3) require(copies==2 && (int)a[1]==41 && (int)a[2]==25,"Dense light group size");
                if (program==0) require((int)a[1]==64 && (int)a[2]==64*copies,"Cloud hemisphere count");
                if (program==9) require((int)a[1]==16 && (int)a[2]==10,"Sky view extent");
                if (program==8) require((int)a[1]==27 && (int)a[2]==17,"Air volume extent");
                if (program==12) require((int)a[1]==(copies==1?10:21) && (int)a[2]==(copies==1?6:13),"Fog grid extent");
                if (program==10) require((int)a[1]==(copies==2?11:5) && (int)a[2]==(copies==2?50:23),"Glare tile reduction");
                if (program==11) require((int)a[1]==(copies==2?11:5) && (int)a[2]==(copies==2?7:3),"Glare convolution");
                if (program==6) require(dropletsReady && (int)a[1]==23*9 && (int)a[2]==23,"Precipitation order or extent");
                phase++;
                computeBarrier=copyBarrier=false;
                dispatches++;
            }
            case "vkCmdBindPipeline" -> {
                require((int)a[1]==VK_PIPELINE_BIND_POINT_COMPUTE,"Unexpected non-compute pipeline");
                bound=(long)a[2];
            }
            case "vkCmdPipelineBarrier" -> {
                if(a[4]==null) {
                    var barrier=((VkImageMemoryBarrier.Buffer)a[6]).get(0);
                    require(handles.contains(barrier.image()),"Image transition");
                    break;
                }
                var barrier=((VkMemoryBarrier.Buffer)a[4]).get(0);
                if(phase==9 && copies==2) {
                    if((barrier.srcAccessMask()&VK_ACCESS_SHADER_READ_BIT)!=0 &&
                            (barrier.dstAccessMask()&VK_ACCESS_TRANSFER_WRITE_BIT)!=0) clearReady=true;
                    if(cleared && (barrier.srcAccessMask()&VK_ACCESS_TRANSFER_WRITE_BIT)!=0 &&
                            (barrier.dstAccessMask()&VK_ACCESS_SHADER_READ_BIT)!=0) dropletsReady=true;
                }
                if ((barrier.srcAccessMask()&VK_ACCESS_SHADER_WRITE_BIT)!=0) {
                    computeBarrier|=(barrier.dstAccessMask()&VK_ACCESS_SHADER_READ_BIT)!=0;
                    copyBarrier|=(barrier.dstAccessMask()&VK_ACCESS_TRANSFER_READ_BIT)!=0;
                }
            }
            case "vkCmdCopyBufferToImage" -> {
                var r=((VkBufferImageCopy.Buffer)a[4]).get(0);
                require((int)a[3]==VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL && r.imageExtent().depth()==64
                        && sizes.get((Long)a[1])==64L*64*64*4,"Noise transfer");
                noiseUploads++;
            }
            case "vkCmdCopyImage" -> {
                require(phase==new int[]{5,7,13}[copies] && copyBarrier,"Copy before last dispatch or visibility barrier");
                phase=0;
                var r=((VkImageCopy.Buffer)a[5]).get(0);
                require((long)a[3]==702 && (int)a[2]==VK_IMAGE_LAYOUT_GENERAL && (int)a[4]==VK_IMAGE_LAYOUT_GENERAL
                        && r.srcSubresource().layerCount()==1 && r.dstSubresource().layerCount()==1,"Destination image");
                require(4L*r.extent().width()*r.extent().height()==sizes.get((Long)a[1]),"Output bounds");
                copies++;
            }
            case "vkGetQueryPoolResults" -> {
                require(((int)a[6]&VK_QUERY_RESULT_WAIT_BIT)==0,"Unexpected GPU wait");
                require(queryIndex==queryCount && (int)a[3]==queryCount,"Missing or stale timestamps");
                for(int i=0;i<queryCount;i++) ((LongBuffer)a[4]).put(i,1000L*i);
            }
            case "vkCmdResetQueryPool" -> {
                queryCount=(int)a[3];
                queryIndex=0;
                require(queryCount==(copies==1 ? FrameStats.QUERIES : 2),"Unexpected timestamp range");
            }
            case "vkCmdWriteTimestamp" -> require((int)a[3]==queryIndex++ && queryIndex<=queryCount,"Stage order");
            case "vkBindBufferMemory","vkBindImageMemory","vkCmdBindDescriptorSets","memoryBarrier" -> {}
            default -> throw new AssertionError("Unmocked command "+name);
        }
        return VK_SUCCESS;
    }
}
